# Payments Ledger

Multi-tenant payments-ledger API with correctness-gated CI/CD.
CSE 816 Software Production Engineering capstone (team of two).

## What it does

Businesses (tenants) get an API key and hold wallets for their own customers.
Every money movement is a double-entry transaction whose entries sum to zero.
A reconciler checks the books continuously, and a Jenkins gate automatically
rolls back any release that breaks them.

## Architecture

_Diagram coming in M4._

GitHub → Jenkins → Docker Hub → Ansible → Kubernetes (minikube), with Vault, HPA and ELK.

## Repository layout

| Path | Contents |
|---|---|
| `db/schema.sql` | PostgreSQL schema: tenants, api_keys, accounts, transactions, entries |
| `api/openapi.yaml` | API contract: the four operations |

## Running it

_`make up` / `make down` arrive in M1._

## Team

| Member A: Ledger and delivery pipeline | Member B: Platform, tenancy and observability |
|---|---|
| _name_ | _name_ |

## Measurements

| Metric | Value | When |
|---|---|---|
| Jenkins memory (idle) | 743 MiB | Phase 0 |
| minikube memory (empty cluster) | 545 MiB | Phase 0 |
| WSL memory used (Jenkins + empty minikube) | 4.0 GiB of 15 GiB | Phase 0 |