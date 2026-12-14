# One-command environment for the Payments Ledger.
#   make up      build everything from nothing
#   make down    delete everything (the whole minikube cluster)
#   make keys    print the admin token and the QuickMart / RideNow API keys

INVENTORY := ansible/inventory.ini
IMAGE     := payments-ledger:local

.PHONY: up down cluster image deploy status keys

up: cluster image deploy

cluster:
	ansible-playbook -i $(INVENTORY) ansible/cluster.yml

image:
	docker build -t $(IMAGE) app
	minikube image load $(IMAGE)

deploy:
	ansible-playbook -i $(INVENTORY) ansible/deploy.yml

status:
	kubectl -n ledger get pods,svc

keys:
	@kubectl -n ledger get secret ledger-api-keys \
	  -o go-template='{{range $$name, $$value := .data}}{{$$name}}={{$$value | base64decode}}{{"\n"}}{{end}}'

down:
	minikube delete