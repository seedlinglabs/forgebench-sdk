------------------------------ MODULE Stream ------------------------------
EXTENDS Naturals

CONSTANTS CancelReader, RetryOnlyBeforeOpen
VARIABLES phase, attempts, aborted, openAt
vars == <<phase, attempts, aborted, openAt>>

Init == /\ phase = "headers"
        /\ attempts = 1
        /\ aborted = FALSE
        /\ openAt = 0

Retry == /\ attempts < 2
         /\ ~aborted
         /\ phase = "headers" \/ (~RetryOnlyBeforeOpen /\ phase = "reading")
         /\ attempts' = attempts + 1
         /\ phase' = "headers"
         /\ UNCHANGED <<aborted, openAt>>
Open == /\ phase = "headers"
        /\ ~aborted
        /\ phase' = "open"
        /\ openAt' = attempts
        /\ UNCHANGED <<aborted, attempts>>
Read == /\ phase = "open"
        /\ phase' = "reading"
        /\ UNCHANGED <<attempts, aborted, openAt>>
Yield == /\ phase = "reading"
         /\ phase' = "open"
         /\ UNCHANGED <<attempts, aborted, openAt>>
Finish == /\ phase \in {"headers", "open", "reading"}
          /\ phase' = "closed"
          /\ UNCHANGED <<attempts, aborted, openAt>>
Abort == /\ phase # "closed"
         /\ ~aborted
         /\ aborted' = TRUE
         /\ phase' = IF phase = "headers" \/ CancelReader THEN "closed" ELSE phase
         /\ UNCHANGED <<attempts, openAt>>

Next == Retry \/ Open \/ Read \/ Yield \/ Finish \/ Abort
Spec == Init /\ [][Next]_vars

AbortUnblocksPendingRead == ~(aborted /\ phase = "reading")
NoReplayAfterOpen == openAt = 0 \/ attempts = openAt
=============================================================================
