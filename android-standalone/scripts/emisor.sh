#!/bin/sh
# Emisor para AceTest: otra copia del motor, en la máquina que lleva el emulador. La prueba le
# manda un vídeo por el 7801 y lo recibe de vuelta por el 8621, como de cualquier otra persona.
set -e
D=$(mktemp -d)
N=outpace-1.7.0-x86_64-unknown-linux-musl
curl -fsSL -o "$D/m.tgz" "https://github.com/outpace-stream/outpace-engine/releases/download/v1.7.0/$N.tar.gz"
echo "a3ba55969a6814855a6890298642f74ebcf59a5f28eacc10bd3dc5846a4ed471  $D/m.tgz" | sha256sum -c -
tar -xzf "$D/m.tgz" -C "$D"
OUTPACE_BIND=127.0.0.1:7801 OUTPACE_RTMP_BIND=127.0.0.1:0 OUTPACE_DATA_DIR="$D/datos" \
  OUTPACE_CACHE_DIR="$D/cache" OUTPACE_PEER_LISTEN=0.0.0.0:8621 OUTPACE_ENABLE_INBOUND=1 \
  nohup "$D/$N/outpace" serve >/tmp/emisor.log 2>&1 &
for i in 1 2 3 4 5 6 7 8 9 10; do
  curl -fs http://127.0.0.1:7801/healthz && exit 0
  sleep 1
done
cat /tmp/emisor.log; exit 1
