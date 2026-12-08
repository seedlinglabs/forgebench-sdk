# SDK SSE cancellation

```mermaid
stateDiagram-v2
    [*] --> WaitingForHeaders: send attempt
    WaitingForHeaders --> WaitingForHeaders: retry eligible 429 or connect failure
    WaitingForHeaders --> Finished: abort or terminal request failure
    WaitingForHeaders --> Reading: successful headers and reader acquired
    Reading --> BetweenEvents: event delivered
    BetweenEvents --> Reading: consumer asks for another event
    Reading --> Closing: sentinel, EOF or read failure
    BetweenEvents --> Closing: consumer exits
    Closing --> Finished: body cleanup settles and reader is released
    Closing --> Finished: caller abort rejects without waiting for body cleanup
    Reading --> Finished: caller abort cancels read and releases reader
    BetweenEvents --> Finished: caller abort cancels body
```

| Model action | Implementation boundary |
| --- | --- |
| Retry | `src/http.ts` `Transport.send` retries before returning a successful response |
| Open | `Transport.send` returns success to the chat or agent generator |
| Read, Yield | `parseSSE` awaits a body read and yields decoded frames |
| Abort | `fetchOnce` aborts the fetch before headers. `parseSSE` cancels its reader after headers and checks the signal before delivering more frames. A dependent signal avoids suppressed events; a scoped poll checks legacy signal state even when an event is suppressed |
| Finish | `parseSSE` removes the abort listener and releases the reader lock. Ordinary exit waits for body cleanup, while caller abort removes observation and rejects without waiting for cleanup, even after it starts |

The model bounds each invocation to two attempts and abstracts frames and the
consumer schedule. Cancellation settles pending reads according to the WHATWG
reader contract. The model treats cancellation as closing the read path. It abstracts event propagation and the completion of body cleanup. Public SDK regressions exercise those runtime behaviors.
The public loopback regression checks actual read rejection and socket closure.
The model checks neither upstream execution after disconnection nor eventual
completion of a server that keeps a stream open without a caller deadline.

The missing-cancel control reproduces successful headers, a pending read and
caller abort without read settlement. The replay control demonstrates the
invariant failing if retry is enabled in the reading state.
