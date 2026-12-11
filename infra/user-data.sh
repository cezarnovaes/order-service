#!/bin/bash
# Runs once, when the instance is created. Deployments run /opt/order-service/deploy.sh <image digest>.
set -euo pipefail
fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
echo '/swapfile none swap sw 0 0' >> /etc/fstab
dnf install -y docker
# Container logs are kept, but capped: without this they grow until the 20 GB disk is full
mkdir -p /etc/docker
echo '{"log-driver": "json-file", "log-opts": {"max-size": "20m", "max-file": "5"}}' > /etc/docker/daemon.json
systemctl enable --now docker
mkdir -p /usr/local/lib/docker/cli-plugins /opt/${name}
curl -fsSL https://github.com/docker/compose/releases/download/v2.40.0/docker-compose-linux-x86_64 \
  -o /usr/local/lib/docker/cli-plugins/docker-compose
# The published checksum, written here: a tampered download stops the setup instead of running as root
echo "bd5835ccbbf06a42dcb5294c65e34a4634b34447afb9ed6fc7adf18a000e0f99  /usr/local/lib/docker/cli-plugins/docker-compose" | sha256sum --check
chmod +x /usr/local/lib/docker/cli-plugins/docker-compose

cat > /opt/${name}/compose.yaml <<'EOF'
services:
  kafka:
    image: apache/kafka:4.3.1@sha256:77e3df9054047a88b520d0cc46e16696d3b22022e1d580aeccd2632df6532837
    mem_limit: 700m
    restart: unless-stopped
    environment:
      KAFKA_NODE_ID: 1
      KAFKA_PROCESS_ROLES: broker,controller
      KAFKA_CONTROLLER_QUORUM_VOTERS: 1@localhost:9093
      KAFKA_LISTENERS: PLAINTEXT://:9092,CONTROLLER://:9093
      KAFKA_ADVERTISED_LISTENERS: PLAINTEXT://kafka:9092
      KAFKA_LISTENER_SECURITY_PROTOCOL_MAP: PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT
      KAFKA_CONTROLLER_LISTENER_NAMES: CONTROLLER
      KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR: 1
      KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR: 1
      KAFKA_TRANSACTION_STATE_LOG_MIN_ISR: 1
      KAFKA_AUTO_CREATE_TOPICS_ENABLE: "false"
      KAFKA_LOG_DIRS: /var/lib/kafka/data
      KAFKA_HEAP_OPTS: -Xmx384m
    volumes:
      - kafka:/var/lib/kafka/data
  app:
    image: ghcr.io/${repository}@$${DIGEST} # by digest: the exact image CI tested and attested, never a tag that can move
    mem_limit: 900m # the JVM takes 75% of this
    restart: unless-stopped
    env_file: app.env
    ports:
      - "8080:8080"
    depends_on:
      - kafka
volumes:
  kafka:
EOF

cat > /opt/${name}/deploy.sh <<'EOF'
#!/bin/bash
set -euo pipefail
cd /opt/${name}
export DIGEST="$1"
umask 077
secret() { aws ssm get-parameter --region ${region} --with-decryption --name "/${name}/$1" --query Parameter.Value --output text; }
{
%{ if public_demo ~}
  echo "SPRING_PROFILES_ACTIVE=demo"
%{ endif ~}
  echo "ADMIN_EMAIL=${admin_email}"
  echo "DB_HOST=${db_host}"
  echo "DB_PORT=5432"
  echo "KAFKA_BOOTSTRAP_SERVERS=kafka:9092"
  echo "LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs" # one JSON object per line, request id included
  for key in DB_PASSWORD JWT_SECRET PAYMENT_WEBHOOK_SECRET ADMIN_PASSWORD; do value=$(secret $key); echo "$key=$value"; done
} > app.env
docker compose pull app
docker compose up --detach --wait --wait-timeout 600
docker image prune --force
EOF
chmod 700 /opt/${name}/deploy.sh
