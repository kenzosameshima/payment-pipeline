#!/usr/bin/env bash
# Makes the certificate the local broker shows, and the certificate authority (CA) that its clients trust.
#
#   scripts/dev-certs.sh [<directory>]     makes them if there are none yet, or if they are about to expire
#
# The directory is .dev-certs/ unless another is given. It gets three files:
#
#   ca.pem           the CA's certificate, for everything that connects to the broker
#   broker.pem       the broker's certificate, for the names redpanda (inside the stack) and localhost (from this machine)
#   broker-key.pem   the broker's private key, for the broker only
#
# For development only. The CA's own key is thrown away once it has signed, so nobody can make another certificate that the
# services would trust. git and Docker builds ignore .dev-certs/. To start over, delete it, run this again and then
# "docker compose up -d --force-recreate".
set -euo pipefail

names="DNS:redpanda, DNS:localhost"
days=365

fail() {
    echo "dev-certs: $*" >&2
    exit 1
}

[[ $# -le 1 && "${1:-}" != -* ]] || fail "usage: scripts/dev-certs.sh [<directory>]"
certs="${1:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/.dev-certs}"
command -v openssl > /dev/null || fail "openssl is needed to make the certificates"

usable() {
    [[ -f "$certs/ca.pem" && -f "$certs/broker.pem" && -f "$certs/broker-key.pem" ]] || return 1
    # Good for another week, and signed by this CA.
    openssl x509 -in "$certs/broker.pem" -noout -checkend 604800 > /dev/null || return 1
    openssl verify -CAfile "$certs/ca.pem" "$certs/broker.pem" > /dev/null 2>&1
}

if usable; then
    exit 0
fi

# What is made here is for its owner only until it is said otherwise, below.
umask 077
mkdir -p "$certs"
# On Linux the broker runs as another user, who has to be able to read the mounted key. So the key itself is readable, and
# this directory keeps the other users of this machine out.
chmod 700 "$certs"
for file in ca.pem broker.pem broker-key.pem; do
    if [[ -d "$certs/$file" ]]; then
        # Docker Desktop makes an empty directory here when the stack is started before there is a certificate.
        rmdir "$certs/$file"
        echo "dev-certs: the stack was started without certificates; run 'docker compose down' before starting it again" >&2
    fi
done

work="$(mktemp -d "$certs/new.XXXXXX")"
trap 'rm -rf "$work"' EXIT
cd "$work"

cat > openssl.cnf << CONFIG
[req]
distinguished_name = subject
prompt = no
[subject]
CN = redpanda
[ca_subject]
CN = payment-pipeline development CA
[ca]
basicConstraints = critical, CA:TRUE, pathlen:0
keyUsage = critical, keyCertSign
subjectKeyIdentifier = hash
[broker]
basicConstraints = critical, CA:FALSE
keyUsage = critical, digitalSignature
extendedKeyUsage = serverAuth
subjectAltName = $names
CONFIG

new_key() {
    openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$1" 2> /dev/null
}

new_key ca-key.pem
sed 's/^distinguished_name = subject$/distinguished_name = ca_subject/' openssl.cnf > ca.cnf
openssl req -x509 -new -key ca-key.pem -config ca.cnf -extensions ca -sha256 -days "$days" -out ca.pem
new_key broker-key.pem
openssl req -new -key broker-key.pem -config openssl.cnf -out broker.csr
openssl x509 -req -in broker.csr -CA ca.pem -CAkey ca-key.pem -set_serial "0x$(openssl rand -hex 16)" \
    -extfile openssl.cnf -extensions broker -sha256 -days "$days" -out broker.pem 2> /dev/null

chmod 644 ca.pem broker.pem broker-key.pem
mv -f ca.pem broker.pem broker-key.pem "$certs/"
echo "dev-certs: made a certificate for the broker in $certs; a stack that is running needs 'docker compose up -d --force-recreate'" >&2
