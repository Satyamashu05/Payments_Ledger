# One-command environment for the Payments Ledger.
#   make up      build everything from nothing
#   make down    delete everything (the whole minikube cluster)

INVENTORY := ansible/inventory.ini
IMAGE     := payments-ledger:local

.PHONY: up down cluster image deploy status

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

down:
	minikube delete