"""DivePilot MCP Bridge Server (FastMCP Streamable HTTP + Android WebSocket).

Single-port server (PORT env var, default 8000):
  GET  /health  - unauthenticated health/readiness probe (never returns secrets)
  POST /mcp     - Streamable HTTP MCP endpoint for Muse (Bearer MCP_AUTH_TOKEN)
  WS   /ws      - WebSocket bridge for DivePilot Android (Bearer DIVEPILOT_BRIDGE_TOKEN)
"""

from __future__ import annotations

import asyncio
import base64
import contextlib
import hmac
import json
import logging
import os
import time
import uuid
from dataclasses import dataclass, field
from typing import Any

import uvicorn
from mcp.server.fastmcp import FastMCP, Image
from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Mount, Route, WebSocketRoute
from starlette.websockets import WebSocket, WebSocketDisconnect

logging.basicConfig(
    level=os.environ.get("LOG_LEVEL", "INFO").upper(),
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)
logger = logging.getLogger("divepilot.bridge")

# Mandatory timeouts & heartbeat parameters
HEARTBEAT_WATCHDOG_TIMEOUT_S = 60.0
WATCHDOG_INTERVAL_S = 5.0
PING_TOOL_TIMEOUT_S = 15.0
DEFAULT_TOOL_TIMEOUT_S = 95.0
RECONNECT_ERROR_MESSAGE = "DivePilot Android reconnected; please retry this tool call"

# Env-only secrets (never hardcoded)
def _get_env_token(name: str) -> str:
    return os.environ.get(name, "").strip()


def extract_bearer_token(auth_header: str | None) -> str:
    if not auth_header:
        return ""
    parts = auth_header.strip().split(" ", 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        return ""
    return parts[1].strip()


def verify_bearer(auth_header: str | None, expected_token: str) -> tuple[bool, int, str]:
    """Constant-time bearer token check using hmac.compare_digest."""
    if not expected_token:
        return False, 503, "server_token_not_configured"
    supplied = extract_bearer_token(auth_header)
    if not supplied:
        return False, 401, "missing_bearer_token"
    if not hmac.compare_digest(supplied.encode("utf-8"), expected_token.encode("utf-8")):
        return False, 401, "invalid_bearer_token"
    return True, 200, "ok"


@dataclass
class PendingCall:
    future: asyncio.Future[dict[str, Any]]
    owner: WebSocket
    tool_name: str
    created_at: float = field(default_factory=time.monotonic)


class BridgeHub:
    """Manages the single active Android WebSocket and owner-scoped pending tool calls."""

    def __init__(self) -> None:
        self._lock = asyncio.Lock()
        self._ws: WebSocket | None = None
        self._write_lock: asyncio.Lock = asyncio.Lock()
        self._connected_at: float | None = None
        self._last_seen: float | None = None
        self._pending: dict[str, PendingCall] = {}
        self._conn_counter = 0
        self._active_conn_id = 0

    def status_payload(self) -> dict[str, Any]:
        now = time.monotonic()
        connected = self._ws is not None
        last_seen_ago = -1.0 if self._last_seen is None else round(max(0.0, now - self._last_seen), 2)
        return {
            "ok": True,
            "androidConnected": connected,
            "lastSeenSecondsAgo": last_seen_ago,
            "pendingPrompts": len(self._pending),
        }

    def is_stale(self, timeout_s: float = HEARTBEAT_WATCHDOG_TIMEOUT_S) -> bool:
        if self._ws is None or self._last_seen is None:
            return False
        return (time.monotonic() - self._last_seen) > timeout_s

    def touch(self, ws: WebSocket) -> None:
        if self._ws is ws:
            self._last_seen = time.monotonic()

    async def register(self, ws: WebSocket) -> int:
        old_ws: WebSocket | None = None
        old_age_s: float | None = None
        old_conn_id = 0
        to_fail: list[PendingCall] = []

        async with self._lock:
            now = time.monotonic()
            if self._ws is not None:
                old_ws = self._ws
                old_conn_id = self._active_conn_id
                old_age_s = round(now - self._connected_at, 2) if self._connected_at is not None else -1.0
                for call_id, entry in list(self._pending.items()):
                    if entry.owner is old_ws:
                        to_fail.append(self._pending.pop(call_id))

            self._conn_counter += 1
            conn_id = self._conn_counter
            self._active_conn_id = conn_id
            self._ws = ws
            self._write_lock = asyncio.Lock()
            self._connected_at = now
            self._last_seen = now

        if old_ws is not None:
            logger.info(
                "Replacing Android WS conn#%d (age=%.2fs) with conn#%d; failing %d pending call(s)",
                old_conn_id,
                old_age_s if old_age_s is not None else -1.0,
                conn_id,
                len(to_fail),
            )
            for entry in to_fail:
                if not entry.future.done():
                    entry.future.set_result(
                        {
                            "status": "error",
                            "error": RECONNECT_ERROR_MESSAGE,
                            "tool": entry.tool_name,
                        }
                    )
            with contextlib.suppress(Exception):
                await old_ws.close(code=1000, reason="Replaced by new connection")
        else:
            logger.info("Android WS conn#%d connected", conn_id)
        return conn_id

    async def unregister(self, ws: WebSocket, reason: str = "disconnected") -> None:
        to_fail: list[PendingCall] = []
        conn_id = 0
        age_s = -1.0
        async with self._lock:
            for call_id, entry in list(self._pending.items()):
                if entry.owner is ws:
                    to_fail.append(self._pending.pop(call_id))
            if self._ws is ws:
                conn_id = self._active_conn_id
                if self._connected_at is not None:
                    age_s = round(time.monotonic() - self._connected_at, 2)
                self._ws = None
                self._connected_at = None

        if conn_id:
            logger.info(
                "Android WS conn#%d closed (reason=%s, age=%.2fs); failed %d pending call(s)",
                conn_id,
                reason,
                age_s,
                len(to_fail),
            )
        for entry in to_fail:
            if not entry.future.done():
                entry.future.set_result(
                    {
                        "status": "error",
                        "error": f"DivePilot Android disconnected ({reason}); please retry this tool call",
                        "tool": entry.tool_name,
                    }
                )

    async def send_json(self, ws: WebSocket, payload: dict[str, Any]) -> None:
        text = json.dumps(payload, ensure_ascii=False)
        async with self._write_lock:
            await ws.send_text(text)

    async def handle_inbound_text(self, ws: WebSocket, raw_text: str) -> None:
        # Every inbound text frame refreshes watchdog last_seen on the active connection.
        self.touch(ws)

        try:
            msg = json.loads(raw_text)
        except json.JSONDecodeError:
            logger.warning("Ignoring non-JSON text frame from Android WS (len=%d)", len(raw_text))
            return

        if not isinstance(msg, dict):
            return

        method = msg.get("method")
        if method == "bridge/ping":
            params = msg.get("params") if isinstance(msg.get("params"), dict) else {}
            ts = params.get("ts", int(time.time() * 1000))
            pong = {"jsonrpc": "2.0", "method": "bridge/pong", "params": {"ts": ts}}
            try:
                await self.send_json(ws, pong)
            except Exception as exc:
                logger.warning("Failed to send bridge/pong: %s", exc)
            return

        msg_id = msg.get("id")
        if msg_id is not None and ("result" in msg or "error" in msg):
            call_id = str(msg_id)
            async with self._lock:
                entry = self._pending.get(call_id)
                if entry is None:
                    logger.warning("Ignoring unsolicited/expired tool response id=%s", call_id)
                    return
                if entry.owner is not ws:
                    logger.warning(
                        "Ignoring tool response id=%s from non-owner connection (tool=%s)",
                        call_id,
                        entry.tool_name,
                    )
                    return
                self._pending.pop(call_id, None)

            if not entry.future.done():
                if "error" in msg and msg["error"] is not None:
                    err = msg["error"]
                    if isinstance(err, dict):
                        err_msg = str(err.get("message") or err)
                    else:
                        err_msg = str(err)
                    entry.future.set_result(
                        {
                            "status": "failed",
                            "tool": entry.tool_name,
                            "error": err_msg,
                        }
                    )
                else:
                    result = msg.get("result")
                    if isinstance(result, dict):
                        entry.future.set_result(result)
                    else:
                        entry.future.set_result({"status": "success", "result": result})

    async def call_tool(
        self,
        name: str,
        arguments: dict[str, Any] | None = None,
        timeout_s: float | None = None,
    ) -> dict[str, Any]:
        effective_timeout = (
            timeout_s
            if timeout_s is not None
            else (PING_TOOL_TIMEOUT_S if name == "ping" else DEFAULT_TOOL_TIMEOUT_S)
        )
        args = arguments or {}
        call_id = str(uuid.uuid4())
        loop = asyncio.get_running_loop()
        fut: asyncio.Future[dict[str, Any]] = loop.create_future()

        async with self._lock:
            ws = self._ws
            if ws is None:
                return {
                    "status": "failed",
                    "tool": name,
                    "error": "DivePilot Android app is not connected. Open DivePilot and tap Connect.",
                }
            self._pending[call_id] = PendingCall(future=fut, owner=ws, tool_name=name)

        request_msg = {
            "jsonrpc": "2.0",
            "id": call_id,
            "method": "tool/call",
            "params": {"name": name, "arguments": args},
        }
        try:
            await self.send_json(ws, request_msg)
        except Exception as exc:
            async with self._lock:
                self._pending.pop(call_id, None)
            logger.warning("Failed sending tool/call %s (id=%s): %s", name, call_id, exc)
            return {
                "status": "failed",
                "tool": name,
                "error": f"Failed to send tool call to Android: {exc}",
            }

        try:
            return await asyncio.wait_for(fut, timeout=effective_timeout)
        except asyncio.TimeoutError:
            async with self._lock:
                self._pending.pop(call_id, None)
            return {
                "status": "unknown",
                "tool": name,
                "error": f"Timed out after {effective_timeout:.0f}s waiting for DivePilot Android response",
            }

    async def watchdog_loop(self) -> None:
        while True:
            await asyncio.sleep(WATCHDOG_INTERVAL_S)
            stale_ws: WebSocket | None = None
            age_s = 0.0
            async with self._lock:
                if self._ws is not None and self._last_seen is not None:
                    age_s = time.monotonic() - self._last_seen
                    if age_s > HEARTBEAT_WATCHDOG_TIMEOUT_S:
                        stale_ws = self._ws
            if stale_ws is not None:
                logger.warning(
                    "Android WS stale (last_seen=%.1fs ago > %.0fs); closing with 1001",
                    age_s,
                    HEARTBEAT_WATCHDOG_TIMEOUT_S,
                )
                with contextlib.suppress(Exception):
                    await stale_ws.close(code=1001, reason="Heartbeat watchdog timeout")
                await self.unregister(stale_ws, reason="watchdog_timeout")


hub = BridgeHub()


def _create_fastmcp() -> FastMCP:
    kwargs: dict[str, Any] = {
        "stateless_http": True,
        "streamable_http_path": "/mcp",
    }
    try:
        from mcp.server.transport_security import TransportSecuritySettings

        kwargs["transport_security"] = TransportSecuritySettings(
            enable_dns_rebinding_protection=False
        )
    except ImportError:
        pass
    try:
        return FastMCP("DivePilot", **kwargs)
    except TypeError:
        # Older mcp 1.10.x fallback without transport_security parameter
        kwargs.pop("transport_security", None)
        return FastMCP("DivePilot", **kwargs)


mcp = _create_fastmcp()


def _json_text(data: dict[str, Any]) -> str:
    return json.dumps(data, ensure_ascii=False)


@mcp.tool()
async def ping() -> str:
    """Check if the DivePilot Android app is connected and responsive."""
    res = await hub.call_tool("ping", {}, timeout_s=PING_TOOL_TIMEOUT_S)
    return _json_text(res)


@mcp.tool()
async def screenshot() -> Any:
    """Capture a compressed screenshot (max ~720px JPEG). Blocked on password, OTP, bKash, and Nagad screens."""
    res = await hub.call_tool("screenshot", {})
    if res.get("status") == "success" and isinstance(res.get("imageBase64"), str):
        try:
            raw = base64.b64decode(res["imageBase64"], validate=False)
            meta = {
                k: v
                for k, v in res.items()
                if k != "imageBase64"
            }
            return [Image(data=raw, format="jpeg"), _json_text(meta)]
        except Exception as exc:
            return _json_text({"status": "failed", "tool": "screenshot", "error": f"Invalid image bytes: {exc}"})
    return _json_text(res)


@mcp.tool()
async def ui_tree(limit: int = 180, compact: bool = True) -> str:
    """Read visible UI elements with short IDs (e1, e2...), compactText, and delta. Password/OTP values are redacted."""
    clamped = max(10, min(int(limit), 300))
    res = await hub.call_tool("ui_tree", {"limit": clamped, "compact": bool(compact)})
    return _json_text(res)


@mcp.tool()
async def tap(
    x: int | None = None,
    y: int | None = None,
    ref: str | None = None,
    id: str | None = None,
    screen_version: int | None = None,
    observe: bool = True,
) -> str:
    """Tap screen by short id (e.g. e3), element ref, or (x, y). Pass screen_version from ui_tree/uiSummary to prevent stale mis-taps."""
    args: dict[str, Any] = {"observe": bool(observe)}
    if x is not None:
        args["x"] = int(x)
    if y is not None:
        args["y"] = int(y)
    if id is not None and id.strip():
        args["id"] = id.strip()
    if ref is not None and ref.strip():
        args["ref"] = ref.strip()
    if screen_version is not None and int(screen_version) > 0:
        args["screen_version"] = int(screen_version)
    res = await hub.call_tool("tap", args)
    return _json_text(res)


@mcp.tool()
async def tap_id(
    element_id: str,
    screen_version: int | None = None,
    observe: bool = True,
) -> str:
    """Tap a UI element directly by its short ID (e.g. 'e4'). Pass screen_version to reject stale clicks if screen changed."""
    args: dict[str, Any] = {"id": element_id.strip(), "observe": bool(observe)}
    if screen_version is not None and int(screen_version) > 0:
        args["screen_version"] = int(screen_version)
    res = await hub.call_tool("tap_id", args)
    return _json_text(res)


@mcp.tool()
async def tap_by_text(
    text: str,
    exact: bool = False,
    index: int = 0,
    screen_version: int | None = None,
    observe: bool = True,
) -> str:
    """Tap the best matching visible UI element by label/text. Prefers interactive controls."""
    args: dict[str, Any] = {
        "text": text.strip(),
        "exact": bool(exact),
        "index": max(0, int(index)),
        "observe": bool(observe),
    }
    if screen_version is not None and int(screen_version) > 0:
        args["screen_version"] = int(screen_version)
    res = await hub.call_tool("tap_by_text", args)
    return _json_text(res)


@mcp.tool()
async def type_text(
    text: str,
    x: int | None = None,
    y: int | None = None,
    ref: str | None = None,
    id: str | None = None,
    screen_version: int | None = None,
    clear_first: bool = True,
    observe: bool = True,
) -> str:
    """Type text into the focused or specified input field. Banking/payment apps require user approval on phone."""
    args: dict[str, Any] = {
        "text": text,
        "clear_first": bool(clear_first),
        "observe": bool(observe),
    }
    if x is not None:
        args["x"] = int(x)
    if y is not None:
        args["y"] = int(y)
    if id is not None and id.strip():
        args["id"] = id.strip()
    if ref is not None and ref.strip():
        args["ref"] = ref.strip()
    if screen_version is not None and int(screen_version) > 0:
        args["screen_version"] = int(screen_version)
    res = await hub.call_tool("type_text", args)
    return _json_text(res)


@mcp.tool()
async def swipe(
    direction: str | None = None,
    x1: int | None = None,
    y1: int | None = None,
    x2: int | None = None,
    y2: int | None = None,
    observe: bool = True,
) -> str:
    """Swipe by direction (up/down/left/right) or explicit coordinates (x1, y1, x2, y2). Returns compact uiSummary."""
    args: dict[str, Any] = {"observe": bool(observe)}
    if direction is not None and direction.strip():
        args["direction"] = direction.strip().lower()
    for key, val in (("x1", x1), ("y1", y1), ("x2", x2), ("y2", y2)):
        if val is not None:
            args[key] = int(val)
    res = await hub.call_tool("swipe", args)
    return _json_text(res)


@mcp.tool()
async def scroll_until_text(
    text: str,
    direction: str = "up",
    max_scrolls: int = 6,
    exact: bool = False,
    tap_when_found: bool = False,
    observe: bool = True,
) -> str:
    """Scroll on-device until the target text appears (with end-of-page stuck brake). Optionally taps immediately."""
    res = await hub.call_tool(
        "scroll_until_text",
        {
            "text": text.strip(),
            "direction": direction.strip().lower(),
            "max_scrolls": max(1, min(int(max_scrolls), 10)),
            "exact": bool(exact),
            "tap_when_found": bool(tap_when_found),
            "observe": bool(observe),
        },
    )
    return _json_text(res)


@mcp.tool()
async def open_app(package_name: str, observe: bool = True) -> str:
    """Launch an installed Android app by package name and verify foreground app changed."""
    res = await hub.call_tool(
        "open_app",
        {"package_name": package_name.strip(), "observe": bool(observe)},
    )
    return _json_text(res)


@mcp.tool()
async def open_url(url: str, observe: bool = True) -> str:
    """Open a safe HTTPS URL directly (http/javascript/file/credentials are blocked)."""
    res = await hub.call_tool(
        "open_url",
        {"url": url.strip(), "observe": bool(observe)},
    )
    return _json_text(res)


@mcp.tool()
async def press_back(observe: bool = True) -> str:
    """Press Android Back button and verify whether the screen changed."""
    res = await hub.call_tool("press_back", {"observe": bool(observe)})
    return _json_text(res)


@mcp.tool()
async def press_home(observe: bool = True) -> str:
    """Press Android Home button and verify whether the foreground app changed."""
    res = await hub.call_tool("press_home", {"observe": bool(observe)})
    return _json_text(res)


@mcp.tool()
async def batch_actions(
    steps: list[dict[str, Any]],
    stop_on_error: bool = True,
    observe_after: bool = True,
) -> str:
    """Execute up to 8 action steps in ONE round-trip (tap, tap_id, tap_by_text, type_text, swipe, scroll_until_text, open_app, open_url, press_back, press_home, wait). Stops on privacy block/denial/stale/stuck/error and returns one compact uiSummary."""
    trimmed = steps[:8] if isinstance(steps, list) else []
    res = await hub.call_tool(
        "batch_actions",
        {
            "steps": trimmed,
            "stop_on_error": bool(stop_on_error),
            "observe_after": bool(observe_after),
        },
    )
    return _json_text(res)


@mcp.tool()
async def wait(ms: int = 1000) -> str:
    """Wait for the given duration in milliseconds (clamped 100..15000) on the phone."""
    clamped = max(100, min(int(ms), 15_000))
    res = await hub.call_tool("wait", {"ms": clamped})
    return _json_text(res)


@mcp.tool()
async def get_current_app() -> str:
    """Get the currently active foreground app package and activity name."""
    res = await hub.call_tool("get_current_app", {})
    return _json_text(res)


async def health_endpoint(request: Request) -> JSONResponse:
    return JSONResponse(hub.status_payload())


async def ws_endpoint(websocket: WebSocket) -> None:
    await websocket.accept()
    await hub.register(websocket)
    reason = "client_closed"
    try:
        while True:
            message = await websocket.receive()
            if message["type"] == "websocket.disconnect":
                reason = f"disconnect_code_{message.get('code', '')}"
                break
            text = message.get("text")
            if text is not None:
                await hub.handle_inbound_text(websocket, text)
    except WebSocketDisconnect as exc:
        reason = f"disconnect_code_{exc.code}"
    except Exception as exc:
        reason = f"error_{type(exc).__name__}"
        logger.warning("Android WS loop error: %s", exc)
    finally:
        await hub.unregister(websocket, reason=reason)


class BearerAuthMiddleware:
    """ASGI middleware enforcing separate Bearer tokens for /mcp and /ws before accept."""

    def __init__(self, app: Any) -> None:
        self.app = app

    @staticmethod
    def _header(scope: dict[str, Any], name: bytes) -> str | None:
        for k, v in scope.get("headers", []):
            if k.lower() == name:
                return v.decode("latin-1")
        return None

    async def _send_json_error(self, send: Any, status: int, code: str) -> None:
        body = json.dumps({"ok": False, "error": code}).encode("utf-8")
        await send(
            {
                "type": "http.response.start",
                "status": status,
                "headers": [
                    (b"content-type", b"application/json"),
                    (b"content-length", str(len(body)).encode("ascii")),
                    (b"www-authenticate", b"Bearer"),
                ],
            }
        )
        await send({"type": "http.response.body", "body": body})

    async def __call__(self, scope: dict[str, Any], receive: Any, send: Any) -> None:
        scope_type = scope.get("type")
        path = scope.get("path", "")

        if scope_type == "http" and (path == "/mcp" or path.startswith("/mcp/")):
            ok, status, err = verify_bearer(
                self._header(scope, b"authorization"),
                _get_env_token("MCP_AUTH_TOKEN"),
            )
            if not ok:
                logger.warning("Rejected /mcp request (%d %s)", status, err)
                await self._send_json_error(send, status, err)
                return

        if scope_type == "websocket" and path == "/ws":
            ok, status, err = verify_bearer(
                self._header(scope, b"authorization"),
                _get_env_token("DIVEPILOT_BRIDGE_TOKEN"),
            )
            if not ok:
                logger.warning("Rejected /ws handshake (%d %s)", status, err)
                extensions = scope.get("extensions") or {}
                if "websocket.http.response" in extensions:
                    body = json.dumps({"ok": False, "error": err}).encode("utf-8")
                    await send(
                        {
                            "type": "websocket.http.response.start",
                            "status": status,
                            "headers": [
                                (b"content-type", b"application/json"),
                                (b"content-length", str(len(body)).encode("ascii")),
                            ],
                        }
                    )
                    await send({"type": "websocket.http.response.body", "body": body})
                else:
                    await send({"type": "websocket.close", "code": 1008, "reason": err})
                return

        await self.app(scope, receive, send)


mcp_http_app = mcp.streamable_http_app()


@contextlib.asynccontextmanager
async def lifespan(_app: Starlette):
    watchdog_task = asyncio.create_task(hub.watchdog_loop(), name="bridge-watchdog")
    logger.info("DivePilot MCP bridge starting (watchdog=%.0fs)", HEARTBEAT_WATCHDOG_TIMEOUT_S)
    try:
        async with mcp.session_manager.run():
            yield
    finally:
        watchdog_task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await watchdog_task


_starlette_app = Starlette(
    routes=[
        Route("/health", health_endpoint, methods=["GET"]),
        WebSocketRoute("/ws", ws_endpoint),
        # Mounted at "/" with streamable_http_path="/mcp" so POST /mcp never 307-redirects to /mcp/.
        Mount("/", app=mcp_http_app),
    ],
    lifespan=lifespan,
)

app = BearerAuthMiddleware(_starlette_app)


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "8000"))
    # CRITICAL for Render proxy: disable WS ping/pong control frames so uvicorn
    # does not drop healthy connections at ~55s; app-layer bridge/ping handles liveness.
    uvicorn.run(
        app,
        host="0.0.0.0",
        port=port,
        ws_ping_interval=None,
        ws_ping_timeout=None,
        proxy_headers=True,
        forwarded_allow_ips="*",
    )
