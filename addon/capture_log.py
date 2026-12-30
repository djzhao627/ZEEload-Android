"""极载 ZEEload · 抓包 addon（capture_log.py）。

独立于 zeekr_log.py（侧载注入用），只做记录，不改写流量：

- <capture_out>/requests.jsonl     每条 HTTP(S) 请求一行 JSON（请求/响应头、状态、耗时、正文引用）
- <capture_out>/bodies/<id>-request.bin / <id>-response.bin   正文内容（每个最多 capture_body_limit 字节）
- <capture_out>/ws.jsonl           WebSocket 消息（文本消息保存预览）
- <capture_out>/PAUSED             该文件存在时暂停记录（流量照常经过代理转发）

用法：
    mitmdump -s capture_log.py --set capture_out=/opt/zeeload/capture/<stamp> ...
"""

from __future__ import annotations

import json
import os
import time

from mitmproxy import ctx, http

DEFAULT_BODY_LIMIT = 2 * 1024 * 1024
WS_PREVIEW_LEN = 2048
URL_LOG_LEN = 160


def _iso(t: float | None = None) -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%S%z", time.localtime(t if t else time.time()))


def _pairs(headers) -> list:
    """把 headers 转成 [[name, value], ...]，保留重复的 name（如 set-cookie）。"""
    try:
        return [[str(k), str(v)] for k, v in headers.items(multi=True)]
    except TypeError:
        return [[str(k), str(v)] for k, v in headers.items()]


class CaptureLog:
    def __init__(self) -> None:
        self._jsonl = None
        self._ws_jsonl = None
        self._out = ""
        self._bodies = ""
        self._seq = 0
        self._limit = DEFAULT_BODY_LIMIT
        self._opened = False

    # ---- mitmproxy 生命周期 ----

    def load(self, loader) -> None:
        loader.add_option("capture_out", str, "", "抓包输出目录；为空则不记录")
        loader.add_option(
            "capture_body_limit",
            int,
            DEFAULT_BODY_LIMIT,
            "单个请求/响应正文最多保存多少字节；0 = 不保存正文",
        )
        loader.add_option(
            "capture_pause_file",
            str,
            "",
            "该文件存在时暂停记录（默认 <capture_out>/PAUSED）；流量照常转发",
        )

    def running(self) -> None:
        self._open()
        if self._out:
            ctx.log.warn(
                f"capture: 开始记录 → {self._out}（正文上限 {self._limit} 字节/个，"
                f"暂停文件 {self._pause_path()}）"
            )

    def done(self) -> None:
        for attr in ("_jsonl", "_ws_jsonl"):
            fh = getattr(self, attr)
            if fh is not None:
                try:
                    fh.close()
                except Exception:
                    pass
                setattr(self, attr, None)

    # ---- 钩子 ----

    def request(self, flow: http.HTTPFlow) -> None:
        # 暂停期间进来的请求整个跳过（response 钩子不再记录）
        try:
            if self._paused():
                flow.metadata["cap_skip"] = True
                return
        except Exception:
            pass
        flow.metadata["cap_t0"] = time.time()

    def responseheaders(self, flow: http.HTTPFlow) -> None:
        """对大响应/未知长度响应设置流式前缀捕获，避免把大文件整个读进内存。"""
        try:
            if flow.metadata.get("cap_skip"):
                return
            resp = flow.response
            if resp is None or resp.stream:
                return
            if resp.status_code == 101:  # WebSocket 升级，交给 websocket_message 记录
                return
            limit = self._limit
            if limit <= 0:
                return
            clen = _content_length(resp.headers.get("content-length"))
            # 已知长度且不超过上限：留给 response 钩子整读（能正确拿到解压后的正文）
            if 0 <= clen <= limit:
                return
            # 超过上限 / 长度未知（chunked）：流式转发同时截取前 limit 字节
            state = {"buf": bytearray(), "total": 0}
            flow.metadata["cap_stream"] = state

            def _stream(chunk: bytes):
                try:
                    if chunk:
                        state["total"] += len(chunk)
                        room = limit - len(state["buf"])
                        if room > 0:
                            state["buf"].extend(chunk[:room])
                except Exception:
                    pass
                return chunk

            resp.stream = _stream
        except Exception as exc:  # 记录/捕获失败不能影响代理转发
            ctx.log.warn(f"capture: responseheaders 处理失败: {exc}")

    def response(self, flow: http.HTTPFlow) -> None:
        try:
            if flow.metadata.get("cap_skip") or flow.metadata.get("cap_recorded"):
                return
            if self._paused():
                flow.metadata["cap_skip"] = True
                return
            self._record_http(flow)
        except Exception as exc:
            ctx.log.warn(f"capture: 记录响应失败: {exc}")

    def error(self, flow: http.HTTPFlow) -> None:
        try:
            if flow.metadata.get("cap_skip") or flow.metadata.get("cap_recorded"):
                return
            if self._paused():
                flow.metadata["cap_skip"] = True
                return
            self._record_http(flow, error=str(flow.error) if flow.error else "error")
        except Exception as exc:
            ctx.log.warn(f"capture: 记录失败请求出错: {exc}")

    def websocket_message(self, flow: http.HTTPFlow) -> None:
        try:
            if self._paused():
                return
            if not self._ensure_open():
                return
            ws = getattr(flow, "websocket", None)
            if ws is None or not ws.messages:
                return
            m = ws.messages[-1]
            content = m.content or b""
            msg_type = getattr(getattr(m, "type", None), "name", "")
            is_text = bool(getattr(m, "is_text", False)) or msg_type.upper() == "TEXT"
            rec = {
                "t": float(getattr(m, "timestamp", 0) or time.time()),
                "ts": _iso(),
                "host": flow.request.host,
                "path": flow.request.path,
                "url": flow.request.pretty_url,
                "client": _client_ip(flow),
                "dir": "c2s" if m.from_client else "s2c",
                "type": "text" if is_text else "binary",
                "size": len(content),
            }
            if is_text:
                try:
                    rec["preview"] = content[:WS_PREVIEW_LEN].decode("utf-8", "replace")
                except Exception:
                    pass
            else:
                rec["preview_b64"] = _b64(content[:64])
            if self._ws_jsonl is not None:
                self._ws_jsonl.write(json.dumps(rec, ensure_ascii=False) + "\n")
        except Exception as exc:
            ctx.log.warn(f"capture: 记录 WebSocket 消息失败: {exc}")

    # ---- 内部 ----

    def _pause_path(self) -> str:
        p = ctx.options.capture_pause_file
        return p or (os.path.join(self._out, "PAUSED") if self._out else "")

    def _paused(self) -> bool:
        p = self._pause_path()
        return bool(p) and os.path.exists(p)

    def _open(self) -> None:
        out = ctx.options.capture_out
        self._out = out
        try:
            self._limit = max(0, int(ctx.options.capture_body_limit))
        except Exception:
            self._limit = DEFAULT_BODY_LIMIT
        if not out:
            return
        os.makedirs(out, exist_ok=True)
        self._bodies = os.path.join(out, "bodies")
        os.makedirs(self._bodies, exist_ok=True)
        self._jsonl = open(os.path.join(out, "requests.jsonl"), "a", encoding="utf-8", buffering=1)
        self._ws_jsonl = open(os.path.join(out, "ws.jsonl"), "a", encoding="utf-8", buffering=1)
        self._opened = True

    def _ensure_open(self) -> bool:
        if not self._opened:
            self._open()
        return self._jsonl is not None

    def _base(self, flow: http.HTTPFlow) -> dict:
        req = flow.request
        try:
            t0 = float(flow.metadata.get("cap_t0") or req.timestamp_start or time.time())
        except Exception:
            t0 = time.time()
        return {
            "type": "http",
            "id": 0,
            "t": t0,
            "ts": _iso(t0),
            "client": _client_ip(flow),
            "scheme": req.scheme,
            "method": req.method,
            "host": req.host,
            "port": req.port,
            "path": req.path,
            "url": req.pretty_url,
            "http_version": req.http_version,
            "req_headers": _pairs(req.headers),
            "req_body_size": 0,
            "req_body_saved": False,
            "req_body_file": None,
            "req_body_truncated": False,
            "resp_headers": None,
            "resp_body_size": 0,
            "resp_body_saved": False,
            "resp_body_file": None,
            "resp_body_truncated": False,
        }

    def _record_http(self, flow: http.HTTPFlow, error: str | None = None) -> None:
        if not self._ensure_open():
            return
        resp = flow.response
        rec = self._base(flow)
        self._seq += 1
        rec["id"] = self._seq
        flow.metadata["cap_recorded"] = True
        flow.metadata["cap_id"] = self._seq

        # 请求正文
        try:
            req_body = flow.request.get_content(strict=False) or b""
        except Exception:
            req_body = b""
        self._attach_body(rec, "req", req_body, len(req_body), False)

        if resp is not None:
            rec["status"] = resp.status_code
            rec["reason"] = resp.reason
            rec["resp_http_version"] = resp.http_version
            rec["resp_headers"] = _pairs(resp.headers)
            rec["resp_content_type"] = (resp.headers.get("content-type") or "").split(";")[0].strip()
            st = flow.metadata.get("cap_stream")
            if st is not None:
                data = bytes(st["buf"])
                total = int(st["total"])
                clen = _content_length(resp.headers.get("content-length"))
                truncated = total > len(data) or (clen > len(data))
                self._attach_body(rec, "resp", data, total, truncated)
            else:
                try:
                    data = resp.get_content(strict=False) or b""
                except Exception:
                    data = b""
                self._attach_body(rec, "resp", data, len(data), False)
            try:
                end = resp.timestamp_end or time.time()
                rec["duration_ms"] = round(max(0.0, (end - rec["t"]) * 1000.0), 1)
            except Exception:
                pass
        else:
            rec["error"] = error or "no response"
        if error and resp is not None:
            rec["error"] = error

        self._write(rec)
        self._log_line(rec)

    def _attach_body(self, rec: dict, kind: str, data: bytes, total: int, truncated: bool) -> None:
        prefix = "req" if kind == "req" else "resp"
        rec[f"{prefix}_body_size"] = int(total)
        if self._limit <= 0 or not data:
            rec[f"{prefix}_body_saved"] = False
            return
        if len(data) > self._limit:
            data = data[: self._limit]
            truncated = True
        name = f"{rec['id']:06d}-{'request' if kind == 'req' else 'response'}.bin"
        try:
            with open(os.path.join(self._bodies, name), "wb") as fh:
                fh.write(data)
            rec[f"{prefix}_body_saved"] = True
            rec[f"{prefix}_body_file"] = f"bodies/{name}"
            rec[f"{prefix}_body_truncated"] = bool(truncated)
            rec[f"{prefix}_body_saved_bytes"] = len(data)
        except Exception as exc:
            ctx.log.warn(f"capture: 写入正文失败 {name}: {exc}")

    def _write(self, rec: dict) -> None:
        if self._jsonl is None:
            return
        try:
            self._jsonl.write(json.dumps(rec, ensure_ascii=False) + "\n")
        except Exception as exc:
            ctx.log.warn(f"capture: 写入 requests.jsonl 失败: {exc}")

    def _log_line(self, rec: dict) -> None:
        try:
            url = rec.get("url") or ""
            if len(url) > URL_LOG_LEN:
                url = url[:URL_LOG_LEN] + "…"
            if rec.get("error") and "status" not in rec:
                ctx.log.warn(f"capture: #{rec['id']} ERR {rec['method']} {url} ({rec['error']})")
                return
            size = rec.get("resp_body_size") or 0
            ms = rec.get("duration_ms")
            extra = f", {ms}ms" if ms is not None else ""
            ctx.log.warn(
                f"capture: #{rec['id']} {rec.get('status', '-')} {rec['method']} {url} ({_human(size)}{extra})"
            )
        except Exception:
            pass


def _client_ip(flow: http.HTTPFlow) -> str:
    try:
        peer = flow.client_conn.peername
        if peer:
            return str(peer[0])
    except Exception:
        pass
    return ""


def _content_length(v) -> int:
    try:
        n = int(str(v).strip())
        return n if n >= 0 else -1
    except Exception:
        return -1


def _human(n: int) -> str:
    n = float(n or 0)
    for unit in ("B", "k", "M", "G"):
        if n < 1024 or unit == "G":
            return f"{n:.0f}{unit}" if unit == "B" else f"{n:.1f}{unit}"
        n /= 1024.0
    return f"{n:.1f}G"


def _b64(b: bytes) -> str:
    import base64

    return base64.b64encode(b).decode("ascii")


addons = [CaptureLog()]
