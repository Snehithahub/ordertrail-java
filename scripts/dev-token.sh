#!/usr/bin/env bash
# Local development token: scripts/dev-token.sh "events:write orders:read" [minutes]
set -euo pipefail
cd "$(dirname "$0")/.."
exec java -cp target/ordertrail.jar -Dloader.main=com.ordertrail.tools.DevToken \
  org.springframework.boot.loader.launch.PropertiesLauncher "$@"
