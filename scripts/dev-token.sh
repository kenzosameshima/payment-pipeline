#!/usr/bin/env bash
# Mints a short-lived token for the local stack, signed with a key pair that exists on this machine only.
#
#   scripts/dev-token.sh <subject> <scope>...     prints a token, for example: alice orders:write orders:read
#   scripts/dev-token.sh --keys                   only makes the key pair, if there is none yet
#
# DEV_TOKEN_TTL is how long the token is valid, in seconds (default 900, at most 3600).
#
# For development only. The private key is in .dev-keys/, which git and Docker builds ignore; whoever can read it can be
# anybody, so nothing but the local stack may trust it. To start over, delete .dev-keys/ and restart the services.
set -euo pipefail

# Must match what docker-compose.yml tells the services to accept.
issuer="https://payment-pipeline.localhost/dev"
audience="payment-pipeline"

keys="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/.dev-keys"

fail() {
    echo "dev-token: $*" >&2
    exit 1
}

usage() {
    # The first lines of the comment at the top of this file.
    sed -n '2,7s/^# \{0,1\}//p' "${BASH_SOURCE[0]}" >&2
    exit 2
}

make_keys() {
    if [[ -f "$keys/private.pem" && -f "$keys/public.pem" ]]; then
        return
    fi
    command -v openssl > /dev/null || fail "openssl is needed to make the key pair"
    mkdir -p "$keys"
    # For its owner only. The stack mounts what it needs from here by itself, so nobody else has to get in.
    chmod 700 "$keys"
    if [[ -d "$keys/public.pem" ]]; then
        # Docker Desktop makes an empty directory here when the stack is started before there is a key.
        rmdir "$keys/public.pem"
        echo "dev-token: the stack was started without a key; run 'docker compose down' before starting it again" >&2
    fi
    (umask 077 && openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$keys/private.pem")
    openssl pkey -in "$keys/private.pem" -pubout -out "$keys/public.pem"
    # The services run as an unprivileged user, which has to be able to read the mounted public key.
    chmod 644 "$keys/public.pem"
    echo "dev-token: made a key pair in $keys" >&2
}

base64url() {
    openssl base64 -A | tr '+/' '-_' | tr -d '='
}

[[ $# -gt 0 ]] || usage
if [[ "$1" == "--keys" ]]; then
    make_keys
    exit 0
fi
[[ $# -ge 2 && "$1" != -* ]] || usage

# These go into the token's JSON as they are, so nothing that would need escaping is let through.
for value in "$@"; do
    [[ "$value" =~ ^[A-Za-z0-9._:@/-]+$ ]] || fail "'$value' may only have letters, digits and . _ : @ / -"
done
ttl="${DEV_TOKEN_TTL:-900}"
[[ "$ttl" =~ ^[1-9][0-9]{0,3}$ && "$ttl" -le 3600 ]] || fail "DEV_TOKEN_TTL is a number of seconds, at most 3600"

make_keys

subject="$1"
shift
now="$(date +%s)"
header='{"alg":"RS256","typ":"JWT"}'
claims="{\"iss\":\"$issuer\",\"aud\":\"$audience\",\"sub\":\"$subject\",\"scope\":\"$*\",\"iat\":$now,\"exp\":$((now + ttl))}"

unsigned="$(printf '%s' "$header" | base64url).$(printf '%s' "$claims" | base64url)"
signature="$(printf '%s' "$unsigned" | openssl dgst -sha256 -sign "$keys/private.pem" -binary | base64url)"
printf '%s.%s\n' "$unsigned" "$signature"
