# Sincro TV 2.0

App para **Fire TV Stick 4K Max / Android TV** que reúne guía deportiva (Live Guide + respaldo futbolenlatv.es), reproductor IPTV afinado anti-tirones, red por **Raspberry Gluetun** o **Proton VPN multi-perfil**, radio deportiva sincronizada y **mando web en directo** desde el móvil.

## Novedades de la versión 2.0
- **Motor IPTV anti-tirones**: `DefaultLoadControl` configurable (5 s / 12 s / 22 s), extractores MPEG-TS tolerantes, decoder fallback, cliente OkHttp dedicado para streaming, failover rápido (9 s) y **Auto Frame Rate 50/60 Hz** para eliminar el *judder* en partidos europeos.
- **Control de Gluetun y VPN multi-perfil**: consulta estado/país/IP de Gluetun y **rota el túnel VPN** desde el mando de la tele o el móvil (si el puerto `8000` de Gluetun está publicado), además de soportar múltiples perfiles `.conf` de Proton WireGuard con medición de latencia.
- **Radio Pro sin pausas de GC**: buffer circular off-heap (`ByteBuffer.allocateDirect`), crossfade suave al cambiar retardo, conservación del colchón ante microcortes, **3 modos de audio** (`Solo radio` / `Radio + ambiente estadio` / `Solo tele`) y selector rápido de emisoras (COPE, SER, Onda Cero, Radio Marca, RNE).
- **Base de datos SQLite + FTS4**: búsquedas en milisegundos, consumo mínimo de RAM y migración automática desde v1.26 (`asignaciones.json` y backups `formato: 1`).
- **Interfaz TV 2.0 y Mando móvil (`/mando`)**: secciones **● EN DIRECTO AHORA** (con progreso), **HOY** y **MAÑANA**, chips de deporte, cajón lateral de canales/controles/VPN (`MENU` o mantener `OK`), estadísticas técnicas en pantalla, **código QR** y mando en vivo desde el sofá.

## Activar la rotación de VPN en Gluetun (Raspberry / Portainer)
El proxy HTTP (`8888`) funciona tal cual ya lo tienes. Si además quieres **rotar de servidor VPN desde la tele o el móvil**, basta con publicar el puerto de control de Gluetun en tu `docker-compose` / Portainer:

```yaml
ports:
  - "8888:8888/tcp" # Proxy HTTP (ya lo tienes)
  - "8000:8000/tcp" # Control Server para ver país/IP y reiniciar túnel desde Sincro TV
```

## Publicar una versión
Sube `versionCode` y `versionName` en `app/build.gradle.kts` y haz push a `main`.
GitHub Actions compila, ejecuta las pruebas, firma con `KEYSTORE_BASE64` y publica `SincroTV.apk`.
