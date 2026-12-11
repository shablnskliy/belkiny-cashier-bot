#!/usr/bin/env bash
# Run after build and configuration: sudo bash install-service.sh
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
cd -- "$ROOT"
[[ $EUID -eq 0 ]] || { echo 'Run: sudo bash install-service.sh' >&2; exit 1; }
command -v systemctl >/dev/null || { echo 'This installer requires systemd.' >&2; exit 1; }
[[ -x /usr/bin/java ]] || { echo 'Install the system JDK 21+ first.' >&2; exit 1; }
for path in build/cashier-bot-server.jar products.json belkiny-cashier-bot.service; do
  [[ -f "$path" ]] || { echo "Missing $path. Build and configure the bot first." >&2; exit 1; }
done
DEST=/opt/belkiny-cashier-bot
CONFIG="$ROOT/config.properties"
if [[ -f "$DEST/config.properties" ]]; then CONFIG="$DEST/config.properties"; fi
# The service reads config.properties; an interactive shell's BOT_TOKEN is not inherited.
if [[ ! -f "$CONFIG" ]] || ! grep -Eq '^bot\.token=[[:space:]]*[0-9]+:[A-Za-z0-9_-]+[[:space:]]*$' "$CONFIG"; then
  echo 'For systemd set bot.token in config.properties (not only BOT_TOKEN).' >&2
  exit 1
fi
if ! id belkiny-bot >/dev/null 2>&1; then
  useradd --system --user-group --home-dir "$DEST" --no-create-home --shell /usr/sbin/nologin belkiny-bot
fi
# Stop before replacing files. Re-running keeps the installed database and configuration.
if systemctl is-active --quiet belkiny-cashier-bot.service; then
  systemctl stop belkiny-cashier-bot.service
fi
install -d -m 755 "$DEST" "$DEST/build" "$DEST/lib"
install -d -m 700 -o belkiny-bot -g belkiny-bot "$DEST/data"
if [[ "$ROOT" != "$DEST" ]]; then
  install -m 644 build/cashier-bot-server.jar "$DEST/build/cashier-bot-server.jar"
  for dep in lib/*.jar; do install -m 644 "$dep" "$DEST/lib/"; done
fi
if [[ ! -f "$DEST/config.properties" ]]; then
  install -m 600 -o belkiny-bot -g belkiny-bot config.properties "$DEST/config.properties"
fi
if [[ ! -f "$DEST/products.json" ]]; then
  install -m 640 -o root -g belkiny-bot products.json "$DEST/products.json"
fi
install -m 644 belkiny-cashier-bot.service /etc/systemd/system/belkiny-cashier-bot.service
systemctl daemon-reload
systemctl reset-failed belkiny-cashier-bot.service
systemctl enable --now belkiny-cashier-bot.service
echo 'Service installed. Status: sudo systemctl status belkiny-cashier-bot --no-pager'
echo 'Logs: sudo journalctl -u belkiny-cashier-bot -n 50 --no-pager'
echo 'Runtime files: /opt/belkiny-cashier-bot (existing config, catalog and data are preserved).'
