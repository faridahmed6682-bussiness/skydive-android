# DivePilot MCP Bridge Server

Single-port FastMCP (Streamable HTTP) + WebSocket bridge that lets Muse control DivePilot on Android.

## Endpoints
- `GET /health` — Unauthenticated liveness probe (`ok`, `androidConnected`, `lastSeenSecondsAgo`, `pendingPrompts`)
- `POST /mcp` — Streamable HTTP MCP endpoint (Bearer `MCP_AUTH_TOKEN`)
- `WS /ws` — Android WebSocket bridge (Bearer `DIVEPILOT_BRIDGE_TOKEN`)

## Render Deploy
1. Create a **Blueprint** pointing to this repo (`server/render.yaml`).
2. In the Render dashboard, set:
   - `DIVEPILOT_BRIDGE_TOKEN` (paste this into DivePilot → MCP Bridge)
   - `MCP_AUTH_TOKEN` (paste this into Muse custom MCP connector)
3. Connect Muse to `https://<your-service>.onrender.com/mcp` with Bearer `MCP_AUTH_TOKEN`.
4. Connect DivePilot to `wss://<your-service>.onrender.com/ws` with `DIVEPILOT_BRIDGE_TOKEN`.

## Notes
- `requirements.txt` pins `mcp[cli]>=1.10.0,<2` because FastMCP APIs differ in 2.x.
- Uvicorn runs with `ws_ping_interval=None, ws_ping_timeout=None` because Render's proxy drops WebSocket control ping/pong frames; liveness uses JSON-RPC `bridge/ping` / `bridge/pong` text frames every 15s with a 60s server watchdog.
