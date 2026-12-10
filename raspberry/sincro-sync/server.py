#!/usr/bin/env python3
"""
sincro-sync: servidor ligero de configuración centralizada para Sincro TV.
Guarda una única configuración maestra (ajustes + Gluetun + M3U + canales emparejados)
en /data/config.json con revisiones monotónicas y copias automáticas, para que
todos los Fire TV Stick de casa se mantengan sincronizados automáticamente.

Sin dependencias externas (solo biblioteca estándar de Python 3).
"""

from __future__ import annotations

import datetime
import html
import json
import os
import threading
import time
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

PORT = int(os.environ.get("PORT", "8085"))
DATA_DIR = Path(os.environ.get("DATA_DIR", "/data"))
SYNC_TOKEN = os.environ.get("SYNC_TOKEN", "").strip()
MAX_BODY_BYTES = 8 * 1024 * 1024
MAX_BACKUPS = 15

CONFIG_FILE = DATA_DIR / "config.json"
BACKUP_DIR = DATA_DIR / "backups"
LOCK = threading.Lock()


def now_ms() -> int:
    return int(time.time() * 1000)


def read_store() -> dict:
    if not CONFIG_FILE.exists():
        return {"revision": 0, "updatedAt": 0, "device": "", "payload": None}
    try:
        data = json.loads(CONFIG_FILE.read_text(encoding="utf-8"))
        if isinstance(data, dict) and isinstance(data.get("payload"), dict):
            return {
                "revision": int(data.get("revision", 0)),
                "updatedAt": int(data.get("updatedAt", 0)),
                "device": str(data.get("device", "")),
                "payload": data["payload"],
            }
    except Exception:
        pass
    return {"revision": 0, "updatedAt": 0, "device": "", "payload": None}


def write_store(payload: dict, device: str) -> dict:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    BACKUP_DIR.mkdir(parents=True, exist_ok=True)
    current = read_store()
    rev = int(current.get("revision", 0)) + 1
    record = {
        "revision": rev,
        "updatedAt": now_ms(),
        "device": (device or "desconocido")[:80],
        "payload": payload,
    }
    raw = json.dumps(record, ensure_ascii=False, indent=2)
    tmp = CONFIG_FILE.with_suffix(".json.tmp")
    tmp.write_text(raw, encoding="utf-8")
    os.replace(tmp, CONFIG_FILE)

    # Guarda copia histórica rotativa
    snap = BACKUP_DIR / f"config-rev-{rev:05d}.json"
    snap.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    snaps = sorted(BACKUP_DIR.glob("config-rev-*.json"))
    for old in snaps[:-MAX_BACKUPS]:
        try:
            old.unlink()
        except OSError:
            pass
    return record


def fmt_time(ms: int) -> str:
    if not ms:
        return "Nunca"
    dt = datetime.datetime.fromtimestamp(ms / 1000.0)
    return dt.strftime("%d/%m/%Y %H:%M:%S")


def render_dashboard(store: dict) -> str:
    has_cfg = store["payload"] is not None
    rev = store["revision"]
    device = html.escape(store["device"] or "—")
    updated = html.escape(fmt_time(store["updatedAt"]))
    payload = store["payload"] or {}
    ajustes = payload.get("ajustes") if isinstance(payload.get("ajustes"), dict) else {}
    asig = payload.get("asignaciones") if isinstance(payload.get("asignaciones"), dict) else {}
    net_mode = html.escape(str(ajustes.get("networkMode") or "—"))
    proxy = html.escape(str(ajustes.get("proxy") or "—"))
    gluetun = html.escape(str(ajustes.get("gluetunControl") or "automático"))
    teams = html.escape(str(ajustes.get("team") or "—"))
    radio = html.escape(str(ajustes.get("radioName") or "—"))
    delay = html.escape(str(ajustes.get("delay") if "delay" in ajustes else "—"))
    has_m3u = "Sí" if ajustes.get("m3u") else "No"

    status_badge = (
        f'<span class="badge ok">● Activo · Revisión #{rev}</span>'
        if has_cfg
        else '<span class="badge warn">● Esperando primera sincronización</span>'
    )
    token_note = (
        '<p class="muted">Protegido con <code>SYNC_TOKEN</code> (usa la cabecera <code>X-Sync-Token</code> en Sincro TV).</p>'
        if SYNC_TOKEN
        else '<p class="muted">Modo red local abierto (sin token). Puedes añadir <code>SYNC_TOKEN</code> en Docker si lo deseas.</p>'
    )
    return f"""<!doctype html>
<html lang="es">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Sincro Sync · Raspberry Pi</title>
<style>
  body {{ font-family: system-ui, -apple-system, sans-serif; background: #f6f2ee; color: #241f2a; margin: 0; padding: 24px; }}
  .wrap {{ max-width: 720px; margin: 0 auto; }}
  .card {{ background: #fffdfb; border: 1px solid #e3d9d2; border-radius: 16px; padding: 22px; margin-bottom: 16px; box-shadow: 0 6px 20px rgba(36,31,42,.05); }}
  h1 {{ margin: 0 0 8px; font-size: 24px; }}
  .badge {{ display: inline-block; padding: 5px 12px; border-radius: 999px; font-weight: 600; font-size: 13px; }}
  .badge.ok {{ background: #e3f6ea; color: #19693b; }}
  .badge.warn {{ background: #fff1dc; color: #8c4d00; }}
  .grid {{ display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 12px; margin-top: 14px; }}
  .kv {{ background: #faf6f2; border-radius: 10px; padding: 10px 12px; }}
  .kv small {{ display: block; color: #6e6678; font-size: 12px; margin-bottom: 3px; }}
  .kv strong {{ font-size: 14px; word-break: break-word; }}
  .row {{ display: flex; flex-wrap: wrap; gap: 10px; align-items: center; margin-top: 14px; }}
  button, a.btn {{ background: #e87a5d; color: #fff; border: 0; border-radius: 10px; padding: 10px 16px; font-weight: 600; text-decoration: none; cursor: pointer; font-size: 14px; }}
  a.btn.sec {{ background: #4a4354; }}
  .muted {{ color: #6e6678; font-size: 13px; }}
  #msg {{ margin-top: 10px; font-size: 13px; font-weight: 600; }}
</style>
</head>
<body>
<div class="wrap">
  <div class="card">
    <h1>☁️ Sincro TV · Configuración centralizada</h1>
    {status_badge}
    {token_note}
    <div class="grid">
      <div class="kv"><small>Última actualización</small><strong>{updated}</strong></div>
      <div class="kv"><small>Último dispositivo</small><strong>{device}</strong></div>
      <div class="kv"><small>Canales emparejados</small><strong>{len(asig)}</strong></div>
      <div class="kv"><small>Lista IPTV (M3U)</small><strong>{has_m3u}</strong></div>
      <div class="kv"><small>Modo de red</small><strong>{net_mode}</strong></div>
      <div class="kv"><small>Proxy Gluetun</small><strong>{proxy}</strong></div>
      <div class="kv"><small>Control Gluetun</small><strong>{gluetun}</strong></div>
      <div class="kv"><small>Radio / retardo</small><strong>{radio} ({delay} s)</strong></div>
    </div>
    <div class="kv" style="margin-top:12px"><small>Equipos seguidos</small><strong>{teams}</strong></div>
  </div>
  <div class="card">
    <h2 style="margin:0 0 8px;font-size:18px">Copia maestra</h2>
    <p class="muted">Puedes descargar el JSON maestro o cargar aquí un backup exportado desde cualquier Fire TV Stick para replicarlo al instante al resto.</p>
    <div class="row">
      {'<a class="btn sec" href="/download">Descargar JSON maestro</a>' if has_cfg else ''}
      <input type="file" id="file" accept=".json,application/json">
      <button type="button" id="uploadBtn">Subir JSON como maestro</button>
    </div>
    <div id="msg"></div>
  </div>
</div>
<script>
document.getElementById('uploadBtn').addEventListener('click', async () => {{
  const f = document.getElementById('file').files[0];
  const msg = document.getElementById('msg');
  if (!f) {{ msg.textContent = 'Selecciona primero un archivo .json'; return; }}
  try {{
    const text = await f.text();
    const res = await fetch('/config', {{
      method: 'PUT',
      headers: {{ 'Content-Type': 'application/json' }},
      body: JSON.stringify({{ device: 'Web Raspberry', payload: JSON.parse(text) }})
    }});
    const j = await res.json();
    if (!res.ok || !j.ok) throw new Error(j.error || ('HTTP ' + res.status));
    msg.textContent = 'Guardado correctamente (revisión #' + j.revision + '). Recargando…';
    setTimeout(() => location.reload(), 700);
  }} catch (e) {{
    msg.textContent = 'Error: ' + e.message;
  }}
}});
</script>
</body>
</html>"""


class SyncHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args) -> None:
        ts = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
        print(f"[{ts}] {self.address_string()} {fmt % args}", flush=True)

    def _send_json(self, status: int, data: dict) -> None:
        raw = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def _send_html(self, status: int, body: str) -> None:
        raw = body.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(raw)

    def _authorized(self, query: dict) -> bool:
        if not SYNC_TOKEN:
            return True
        hdr = (self.headers.get("X-Sync-Token") or "").strip()
        if hdr == SYNC_TOKEN:
            return True
        qtok = (query.get("token", [""])[0] or "").strip()
        return qtok == SYNC_TOKEN

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path.rstrip("/") or "/"
        query = parse_qs(parsed.query)

        if path == "/health":
            with LOCK:
                store = read_store()
            self._send_json(
                HTTPStatus.OK,
                {
                    "ok": True,
                    "hasConfig": store["payload"] is not None,
                    "revision": store["revision"],
                    "updatedAt": store["updatedAt"],
                    "device": store["device"],
                },
            )
            return

        if path == "/":
            with LOCK:
                store = read_store()
            self._send_html(HTTPStatus.OK, render_dashboard(store))
            return

        if not self._authorized(query):
            self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "Token incorrecto (X-Sync-Token)"})
            return

        if path == "/config":
            with LOCK:
                store = read_store()
            self._send_json(
                HTTPStatus.OK,
                {
                    "ok": True,
                    "hasConfig": store["payload"] is not None,
                    "revision": store["revision"],
                    "updatedAt": store["updatedAt"],
                    "device": store["device"],
                    "payload": store["payload"],
                },
            )
            return

        if path == "/download":
            with LOCK:
                store = read_store()
            if store["payload"] is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Todavía no hay ninguna configuración guardada"})
                return
            raw = json.dumps(store["payload"], ensure_ascii=False, indent=2).encode("utf-8")
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Disposition", f'attachment; filename="sincro-tv-rev{store["revision"]}.json"')
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Ruta no encontrada"})

    def _handle_write(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path.rstrip("/") or "/"
        query = parse_qs(parsed.query)
        if path != "/config":
            self._send_json(HTTPStatus.NOT_FOUND, {"ok": False, "error": "Usa PUT /config"})
            return
        if not self._authorized(query):
            self._send_json(HTTPStatus.UNAUTHORIZED, {"ok": False, "error": "Token incorrecto (X-Sync-Token)"})
            return

        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length <= 0 or length > MAX_BODY_BYTES:
            self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "Cuerpo vacío o demasiado grande"})
            return

        try:
            body = self.rfile.read(length)
            data = json.loads(body.decode("utf-8"))
        except Exception as exc:
            self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": f"JSON inválido: {exc}"})
            return

        if not isinstance(data, dict):
            self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "El cuerpo debe ser un objeto JSON"})
            return

        if isinstance(data.get("payload"), dict):
            payload = data["payload"]
            device = str(data.get("device") or self.headers.get("X-Device") or "")
        else:
            payload = data
            device = str(self.headers.get("X-Device") or "")

        if payload.get("app") != "sincro-tv":
            self._send_json(HTTPStatus.BAD_REQUEST, {"ok": False, "error": "El JSON no corresponde a Sincro TV (app != sincro-tv)"})
            return

        with LOCK:
            saved = write_store(payload, device)

        self._send_json(
            HTTPStatus.OK,
            {
                "ok": True,
                "hasConfig": True,
                "revision": saved["revision"],
                "updatedAt": saved["updatedAt"],
                "device": saved["device"],
            },
        )

    def do_PUT(self) -> None:
        self._handle_write()

    def do_POST(self) -> None:
        self._handle_write()


def main() -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    server = ThreadingHTTPServer(("0.0.0.0", PORT), SyncHandler)
    print(f"sincro-sync escuchando en 0.0.0.0:{PORT} (datos en {DATA_DIR})", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
