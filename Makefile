# One-command environment for the Payments Ledger.
#   make up      build everything from nothing
#   make down    delete everything (the whole minikube cluster)
#   make keys    print the admin token and the QuickMart / RideNow API keys (read from Vault)
#   make jenkins-vault-creds   the Vault login Jenkins needs (paste once into Jenkins)
#   make traffic | load-hpa | load-ratelimit   k6 scenarios run inside the cluster
#   make violations              open/resolved ledger violations per app version
#   make preload                 cache every third-party image locally (demo without internet)
#   make repair VERSION=<commit> correct everything a rolled-back version broke
#   make kibana  open Kibana on http://localhost:5601 (port-forward; Ctrl+C to stop)

INVENTORY := ansible/inventory.ini
IMAGE     := payments-ledger:local

# Runs a command inside the Vault pod with the root token Ansible stored at initialisation.
VAULT_EXEC = kubectl -n vault exec vault-0 -c vault -- env \
	VAULT_TOKEN=$$(kubectl -n vault get secret vault-root-token -o jsonpath='{.data.token}' | base64 -d)

.PHONY: up down cluster vault elk image deploy status keys jenkins-vault-creds vault-ui kibana traffic load-hpa load-ratelimit violations repair preload

# Vault first: the app's pods fetch their secrets from it at start-up. The logging stack before
# the app, so Filebeat is already watching when the ledger pods write their first lines.
# Set DOCKERHUB_USERNAME / DOCKERHUB_TOKEN to have Vault keep the Docker Hub credentials too.
up: cluster vault elk image deploy

cluster:
	ansible-playbook -i $(INVENTORY) ansible/cluster.yml

vault:
	ansible-playbook -i $(INVENTORY) ansible/vault.yml

elk:
	ansible-playbook -i $(INVENTORY) ansible/elk.yml

preload:
	scripts/preload-images.sh

image:
	docker build -t $(IMAGE) app
	minikube image load $(IMAGE)

deploy:
	ansible-playbook -i $(INVENTORY) ansible/deploy.yml

status:
	kubectl -n ledger get pods,svc
	kubectl -n logging get pods,svc
	kubectl -n vault get pods,svc

keys:
	@$(VAULT_EXEC) vault kv get -format=json secret/ledger/api-keys | python3 -c \
	  'import json,sys; [print(k.upper() + "=" + v) for k, v in sorted(json.load(sys.stdin)["data"]["data"].items())]'

jenkins-vault-creds:
	@echo "Jenkins > Manage Jenkins > Credentials: add 'Username with password', ID: vault-approle"
	@echo "  Username (AppRole role id):   $$(kubectl -n vault get secret jenkins-vault-approle -o jsonpath='{.data.role_id}' | base64 -d)"
	@echo "  Password (AppRole secret id): $$(kubectl -n vault get secret jenkins-vault-approle -o jsonpath='{.data.secret_id}' | base64 -d)"
	@echo "Vault address (used by the Jenkinsfile): http://$$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[?(@.type=="InternalIP")].address}'):30820"

vault-ui:
	@echo "Vault UI: http://localhost:8200  (sign in with: kubectl -n vault get secret vault-root-token -o jsonpath='{.data.token}' | base64 -d)"
	kubectl -n vault port-forward svc/vault 8200:8200

# k6 inside the cluster (scripts/traffic.sh). DURATION is the measured part, e.g. DURATION=120s.
DURATION ?= 60s
traffic:
	scripts/traffic.sh gate $(DURATION)

load-hpa:
	@echo "Watch it scale in another terminal: kubectl -n ledger get hpa,pods -w"
	scripts/traffic.sh hpa $(if $(filter 60s,$(DURATION)),180s,$(DURATION))

load-ratelimit:
	scripts/traffic.sh ratelimit $(DURATION)

violations:
	@scripts/admin-call.sh GET /admin/violations/summary

# Demo step 7. Posts one correction per broken transaction of that version, against the tenant's
# SETTLEMENT account; the reconciler resolves the violations on its next pass (within 5 s).
repair:
	@test -n "$(VERSION)" || { echo "usage: make repair VERSION=<git commit>"; exit 1; }
	@scripts/admin-call.sh POST /admin/corrections/version/$(VERSION)

kibana:
	@echo "Kibana: http://localhost:5601  (dashboard: Payments Ledger: API requests)"
	kubectl -n logging port-forward svc/kibana 5601:5601

down:
	minikube delete