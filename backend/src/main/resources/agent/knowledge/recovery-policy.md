# Recovery approval policy

## Separation of duties

The person who requests a recovery plan cannot approve it. CloudPilot enforces this rule in the database and in the
service layer. An AI agent may investigate and propose, but it is never an approver.

## Required checks

Before approval, confirm all of the following:

- The plan is still in `AWAITING_APPROVAL` and has not expired.
- The plan hash still matches the action and target; a mismatch means the content was tampered with.
- The incident is still unresolved.
- The action is permitted by the operations policy for the current provider.
- The evidence cited by the plan is current and supports the action.

## Execution and verification

Approval executes the action through the restricted operations provider and then polls the metric until it is below
the threshold or the verification timeout expires. A plan that executes but cannot be verified is reported as
`EXECUTED_UNVERIFIED`, not as success.

## Audit

Every proposal, approval, rejection, execution and verification is written to the append-only hash chain. Never edit
or delete audit rows; the database trigger rejects it and the chain verification will detect it.
