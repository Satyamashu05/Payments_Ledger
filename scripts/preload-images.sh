#!/usr/bin/env bash
# Puts every third-party image the demo needs into the local caches, so a slow or missing
# internet connection on demo day changes nothing:
#   - images the cluster runs go into minikube's node (all manifests use imagePullPolicy: IfNotPresent)
#   - images Jenkins' Docker build and Trivy stage use go into the host's Docker cache
# Run it once with internet ("make preload"); run it again after changing a version below.
set -euo pipefail

PROFILE="${MINIKUBE_PROFILE:-minikube}"

# Keep in step with k8s/*.yaml, ansible/roles/*/defaults and k8s/loadgen-job.yaml.
CLUSTER_IMAGES=(
  postgres:16-alpine
  redis:8.12.2-alpine
  hashicorp/vault:2.2.2
  grafana/k6:2.4.0
  docker.elastic.co/elasticsearch/elasticsearch:9.5.7
  docker.elastic.co/logstash/logstash:9.5.7
  docker.elastic.co/kibana/kibana:9.5.7
  docker.elastic.co/beats/filebeat:9.5.7
)

# Keep in step with app/Dockerfile and the Trivy stage in the Jenkinsfile.
BUILD_IMAGES=(
  node:24.24.0-alpine
  eclipse-temurin:21-jdk
  eclipse-temurin:21-jre
  aquasec/trivy:0.69.3@sha256:bcc376de8d77cfe086a917230e818dc9f8528e3c852f7b1aff648949b6258d1c
)

in_host_cache() { docker image inspect "$1" >/dev/null 2>&1; }

for image in "${BUILD_IMAGES[@]}" "${CLUSTER_IMAGES[@]}"; do
  if in_host_cache "$image"; then
    echo "cached   $image"
  else
    echo "pulling  $image"
    docker pull -q "$image" >/dev/null
  fi
done

loaded="$(minikube -p "$PROFILE" image ls 2>/dev/null || true)"
for image in "${CLUSTER_IMAGES[@]}"; do
  name="${image#docker.io/}"
  if grep -q -- "${name}$" <<<"$loaded"; then
    echo "in node  $image"
  else
    echo "loading  $image into minikube ($PROFILE)"
    minikube -p "$PROFILE" image load "$image"
  fi
done

# Trivy's vulnerability database, so the scan stage can run with --skip-db-update offline.
docker run --rm -v trivy-cache:/root/.cache "${BUILD_IMAGES[3]}" image --download-db-only --quiet \
  && echo "trivy DB cached in volume trivy-cache"
echo "All images are local."
