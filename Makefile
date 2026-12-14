# One-command environment for the Payments Ledger.
#   make up      build everything from nothing
#   make down    delete everything (the whole minikube cluster)
#   make keys    print the admin token and the QuickMart / RideNow API keys
#   make kibana  open Kibana on http://localhost:5601 (port-forward; Ctrl+C to stop)

INVENTORY := ansible/inventory.ini
IMAGE     := payments-ledger:local

.PHONY: up down cluster elk image deploy status keys kibana

# The logging stack goes in before the app, so Filebeat is already watching when the
# ledger pods write their first lines.
up: cluster elk image deploy

cluster:
	ansible-playbook -i $(INVENTORY) ansible/cluster.yml

elk:
	ansible-playbook -i $(INVENTORY) ansible/elk.yml

image:
	docker build -t $(IMAGE) app
	minikube image load $(IMAGE)

deploy:
	ansible-playbook -i $(INVENTORY) ansible/deploy.yml

status:
	kubectl -n ledger get pods,svc
	kubectl -n logging get pods,svc

keys:
	@kubectl -n ledger get secret ledger-api-keys \
	  -o go-template='{{range $$name, $$value := .data}}{{$$name}}={{$$value | base64decode}}{{"\n"}}{{end}}'

kibana:
	@echo "Kibana: http://localhost:5601  (dashboard: Payments Ledger: API requests)"
	kubectl -n logging port-forward svc/kibana 5601:5601

down:
	minikube delete