#!/usr/bin/env bash
# Makes the topics, one user per service and what each may do. Everything else is refused. It can be run again: it adds what is
# missing and sets the passwords, but takes no permission away.
#
# Needs rpk, logged in as a superuser (RPK_BROKERS, RPK_ADMIN_HOSTS, RPK_USER, RPK_PASS, RPK_SASL_MECHANISM) and trusting the broker's
# certificate (RPK_TLS_ENABLED, RPK_TLS_CA, RPK_ADMIN_TLS_ENABLED, RPK_ADMIN_TLS_CA), and the passwords of the users:
# ORDER_SERVICE_PASSWORD, PAYMENT_SERVICE_PASSWORD, INVENTORY_SERVICE_PASSWORD, LEDGER_SERVICE_PASSWORD, OPERATOR_PASSWORD.
set -euo pipefail

# Before anything is made. An empty password would be a user whom anybody can be.
: "${ORDER_SERVICE_PASSWORD:?is not set}" "${PAYMENT_SERVICE_PASSWORD:?is not set}" "${INVENTORY_SERVICE_PASSWORD:?is not set}"
: "${LEDGER_SERVICE_PASSWORD:?is not set}" "${OPERATOR_PASSWORD:?is not set}"

topics=(payment.commands payment.events inventory.commands inventory.events)
existing="$(rpk topic list | awk 'NR > 1 { print $1 }')"
create() {
    grep -qxF "$1" <<<"$existing" || rpk topic create "$1" --partitions "$2"
}
for topic in "${topics[@]}"; do
    # Messages with one key stay in order in one partition, and partitions are handled at the same time. A service gains nothing
    # from more listeners (spring.kafka.listener.concurrency, over all its instances) than this. Raising it for a topic in use
    # moves keys to other partitions, so let it run empty first.
    create "$topic" 6
    create "$topic.DLT" 1
done

user() {
    if rpk security user list | grep -qxE "$1[[:space:]]*"; then
        rpk security user update "$1" --new-password "$2" --mechanism SCRAM-SHA-256
    else
        rpk security user create "$1" --new-password "$2" --mechanism SCRAM-SHA-256
    fi
}

allow() {
    local name="$1"
    shift
    rpk security acl create --allow-principal "User:$name" "$@" >/dev/null
}

# publishes <service> <topic>...
publishes() {
    local topic
    for topic in "${@:2}"; do
        allow "$1" --operation write,describe --topic "$topic"
    done
}

# handles <service> <topic>...: reads them as the group of its own name, and puts aside what it cannot handle.
handles() {
    local topic
    allow "$1" --operation read,describe --group "$1"
    for topic in "${@:2}"; do
        allow "$1" --operation read,describe --topic "$topic"
        publishes "$1" "$topic.DLT"
    done
}

user order-service "$ORDER_SERVICE_PASSWORD"
publishes order-service payment.commands inventory.commands
handles order-service payment.events inventory.events

user payment-service "$PAYMENT_SERVICE_PASSWORD"
publishes payment-service payment.events
handles payment-service payment.commands

user inventory-service "$INVENTORY_SERVICE_PASSWORD"
publishes inventory-service inventory.events
handles inventory-service inventory.commands

user ledger-service "$LEDGER_SERVICE_PASSWORD"
handles ledger-service payment.events

# A person, through the console: looks at everything and publishes dead letters again, but cannot give anybody permissions.
user operator "$OPERATOR_PASSWORD"
allow operator --operation read,write,describe,describe-configs --topic '*'
allow operator --operation read,describe,delete --group '*'
allow operator --operation describe,describe-configs --cluster

echo "The topics, users and permissions are ready."
