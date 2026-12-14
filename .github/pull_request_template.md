## What and why

<!-- One or two sentences: what this changes and the reason (link the Projects card). -->

## How it was checked

- [ ] `cd app && ./mvnw test` passes (unit, Testcontainers integration and concurrency tests)
- [ ] Ran it end to end where it matters: `make deploy`, `make traffic` (release gate scenario)
- [ ] For ledger code: entries still sum to zero, locks still taken in ascending account id order,
      and the change is covered by a test that fails without it
- [ ] For Ansible/Kubernetes changes: re-running the playbook changes nothing the second time
- [ ] No secret in the diff (keys, tokens, passwords live in Vault)

## Notes for the reviewer

<!-- Anything to look at first, trade-offs made, follow-ups. -->
