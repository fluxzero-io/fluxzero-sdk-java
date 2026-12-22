# What each step of a Model command sees

**Read first:** [Apply](../manuals/apply.md), [AssertLegal](../manuals/assert-legal.md) and
[InterceptApply](../manuals/intercept-apply.md).

A command can pass through several methods and become several payloads before anything is stored. The important
question is which state each of those methods sees. There is a starting state, intermediate state produced by the
steps, and a final state that the operation proposes to store. Confusing these moments changes the meaning of a rule.

## The next step starts where the previous one ended

Consider a command that an interceptor splits into two parts affecting the same shipment. The shipment starts
with quantity `2`. The first part sets the quantity to `4`; the second adds `3`.

The second part reads `4`, even though the operation has not committed. Its view includes the first part's change.
Its immediate rules also see `4`: “before” means before this part, not before the original command.

There can be another transition within a part. When both the payload and the Model have an `@Apply`, the Model's
method receives the payload's result. It does not independently start from the old Model. Suppose, purely to make
the order visible, that the Model's method doubles the result of the second part:

| Point in the operation | Quantity |
| --- | --- |
| Starting state | 2 |
| After the first part sets the quantity | 4 |
| Second part's immediate rules and payload Apply receive | 4 |
| After the second part's payload Apply adds 3 | 7 |
| After its Model Apply doubles the result | 14 |

The proposed final quantity is `14`, not `10`. The latter would mean the second part started again from `2`.
The payload and Model methods compose a change; they are not competing handlers from which Fluxzero chooses one.
This also explains why applying the same adjustment in both methods performs it twice.

## A final-state rule looks beyond its own part

An `afterHandler = true` rule belongs to a payload, but its Model parameters describe the end of the whole
operation. The payload still identifies the part being checked. The Model state can include changes made by later
parts. The rule therefore answers “is the completed result valid for this part?”, not
“was its immediate result valid?”.

Take a rule that requires a non-negative final quantity. Two parts set the same shipment's quantity in sequence:

| Starting quantity | First part sets | Second part sets | Both final-state checks see | Outcome |
| --- | --- | --- | --- | --- |
| 2 | -1 | 4 | 4 | Accepted; stored quantity is 4 |
| 2 | 4 | -1 | -1 | Refused; stored quantity remains 2 |

In the first row, the first part's final-state rule does not reject the temporary `-1`. By the time that rule runs,
the second part has replaced it. In the second row, even the first part's final-state rule sees `-1` rather than
its own result of `4`.

An immediate rule on the second part would instead see the first part's result. These are different business
questions: whether a step may begin from a state, and whether the combined outcome is acceptable. Changing an
assertion's priority does not move it between those two moments.

## A refusal rejects the operation, not just the last step

Intermediate changes let the steps build on one another, but they are not individually accepted commits. A final
refusal discards the combined changes, including changes to other Models in the same operation.

For example, one operation can remove a shipment and increment its order's completed count. If a final rule refuses
the count, the shipment still exists and the order keeps its original count. The removal is not a completed action
that needs a compensating command. No change event is published for the refused operation.

This explains the boundary of the guarantee. The parts returned by one interceptor belong to one Model operation.
Several commands sent separately have separate operations: a refusal of the second cannot undo an accepted first
command. The Java handler that sends them does not give them a shared rollback boundary.

## The state can change before the operation is accepted

The sequence above describes one evaluation of a command. Another command may change a Model that this evaluation
read. Conflict handling determines whether this proposed result can be accepted or must be evaluated again. That is
why an intermediate value is not proof that the operation has succeeded.

[Concurrent commands](concurrent-commands.md) explains the read dependencies, retries and conflict policies.
The Javadoc of `Apply` and `AssertLegal` defines the detailed method-selection and ordering contracts.
