# Incident response runbook

## First 10 minutes

1. Acknowledge the incident and confirm the affected resource from the monitoring data.
2. Read the incident timeline and the newest investigation report before changing anything.
3. Verify that the evidence is current: check the newest metric timestamp and the evidence collection time.
4. Record what you observed in the incident timeline so the next responder has the same facts.

## Evidence first

Every conclusion must cite stored evidence ids. A hypothesis without evidence is a guess and must not be used to
justify a recovery action. Look for:

- CPU or memory samples from the last 30 minutes and their trend.
- A process sample showing which process owns the CPU.
- Recent deployments, configuration changes or CloudTrail events.
- Whether the incident is already resolved by the time you investigate.

## Escalation

Escalate to the platform owner when the evidence points to a data-loss risk, a security event, or a shared dependency
such as the database or network. Do not run destructive commands while the cause is unknown.

## Communication

Send a short status update every 15 minutes: what is affected, what has been confirmed, what is being tried, and who
owns the next action. Keep speculation out of the update.
