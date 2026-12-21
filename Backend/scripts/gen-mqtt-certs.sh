#!/usr/bin/env bash
set -euo pipefail

# Generates a local ECDSA P-256 Certificate Authority + Mosquitto TLS server cert.
# Usage: ./scripts/gen-mqtt-certs.sh <DOMAIN_OR_LAN_IP> [...]
# Example: ./scripts/gen-mqtt-certs.sh mqtt.yourdomain.com

CERT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/mosquitto/certs"
mkdir -p "$CERT_DIR"

EXTRA_HOSTS=("$@")
if [ ${#EXTRA_HOSTS[@]} -eq 0 ]; then
  echo "Usage: $0 <DOMAIN_OR_LAN_IP> [EXTRA_HOST ...]" >&2
  echo "Example: $0 mqtt.yourdomain.com" >&2
  exit 1
fi

SAN_ENTRIES=("DNS:mosquitto" "DNS:localhost" "IP:127.0.0.1")
for host in "${EXTRA_HOSTS[@]}"; do
  if [[ "$host" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    # Include IP SAN for OpenSSL/Node.js AND DNS SAN for ESP8266 BearSSL minimal X.509 matcher.
    SAN_ENTRIES+=("IP:${host}" "DNS:${host}")
  else
    SAN_ENTRIES+=("DNS:${host}")
  fi
done
SAN_LINE="$(IFS=,; echo "${SAN_ENTRIES[*]}")"

echo "[CERTS] Output dir: $CERT_DIR"
echo "[CERTS] SAN: $SAN_LINE"

# 1. Generate ECDSA P-256 CA key + self-signed CA cert (10 years)
openssl ecparam -name prime256v1 -genkey -noout -out "$CERT_DIR/ca.key"
chmod 600 "$CERT_DIR/ca.key"
openssl req -x509 -new -nodes \
  -key "$CERT_DIR/ca.key" \
  -sha256 -days 3650 \
  -subj "/CN=PC-Power-Control-Local-CA" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -out "$CERT_DIR/ca.crt"
chmod 644 "$CERT_DIR/ca.crt"

# 2. Generate Mosquitto server key + CSR + SAN-signed cert (825 days)
# Remove previous server.key first (may be owned by mosquitto UID 1883, mode 0600).
rm -f "$CERT_DIR/server.key"
openssl ecparam -name prime256v1 -genkey -noout -out "$CERT_DIR/server.key"
openssl req -new \
  -key "$CERT_DIR/server.key" \
  -subj "/CN=pc-power-mqtt" \
  -out "$CERT_DIR/server.csr"

cat > "$CERT_DIR/server_ext.cnf" <<EOF
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=${SAN_LINE}
EOF

openssl x509 -req \
  -in "$CERT_DIR/server.csr" \
  -CA "$CERT_DIR/ca.crt" \
  -CAkey "$CERT_DIR/ca.key" \
  -CAcreateserial \
  -out "$CERT_DIR/server.crt" \
  -days 825 -sha256 \
  -extfile "$CERT_DIR/server_ext.cnf"

chmod 644 "$CERT_DIR/server.crt"
rm -f "$CERT_DIR/server.csr" "$CERT_DIR/server_ext.cnf"

# Set ownership so Mosquitto container (UID 1883) can read server.key securely.
if command -v docker >/dev/null 2>&1; then
  docker run --rm -v "$CERT_DIR:/certs" eclipse-mosquitto:2 \
    sh -c "chown 1883:1883 /certs/server.key && chmod 0600 /certs/server.key"
else
  chmod 600 "$CERT_DIR/server.key"
fi

echo "[CERTS] Done! Generated:"
echo "  CA cert:     $CERT_DIR/ca.crt"
echo "  Server cert: $CERT_DIR/server.crt"
echo "  Server key:  $CERT_DIR/server.key (mode 0600)"
echo ""
echo "Next: paste $CERT_DIR/ca.crt into NodeMCU/pc_power_control/secrets.h (MQTT_CA_CERT)."
