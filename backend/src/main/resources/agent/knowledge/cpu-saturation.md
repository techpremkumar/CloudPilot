# CPU saturation guide

## Confirm saturation

Compare the CPU samples with the configured threshold. A single spike is not an incident: CloudPilot requires several
consecutive samples above the threshold before it opens one. Check the peak, the average, and whether the trend is
rising or falling.

## Find the owner

On the local provider, read the process sample collected during investigation. The top process by CPU share is the
first candidate. On AWS, process-level data is not available from CloudWatch; look at recent deployments, Auto Scaling
events and CloudTrail changes instead.

## Safe options

- Stopping a confirmed runaway process is the lowest-risk action when the process is identified by pid and the
  evidence shows it owns the CPU.
- Rebooting an instance is a medium-risk action. It interrupts every workload on the host and can lose in-memory
  state. Use it only when process-level evidence is unavailable and the instance is safe to restart.
- Scaling out or moving traffic is preferable to rebooting when the service supports it.

## After the action

Watch the metric until it is below the threshold, then record whether recovery was verified. If the metric does not
recover, open a follow-up incident instead of repeating the action.
