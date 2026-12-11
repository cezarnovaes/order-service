#!/bin/bash
# Runs once, when the instance is created, and only prepares the machine. What the app runs with (compose file,
# settings) comes with each deployment: deploy.sh, inside the SSM document.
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
