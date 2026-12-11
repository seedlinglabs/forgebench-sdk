"""Optional content-free schema fb.external.structural/1; uses only public OTel APIs."""

from opentelemetry.sdk.trace import ReadableSpan
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.util.instrumentation import InstrumentationScope
from opentelemetry.sdk.trace.export import SpanExporter
from opentelemetry.trace import SpanContext, TraceFlags, TraceState, Status

SCHEMA = "fb.external.structural/1"
ALLOWED = {
    "operation.kind": {"agent", "tool", "model"},
    "transport": {"http", "stdio", "internal"},
}


def clean_context(ctx):
    if ctx is None:
        return None
    return SpanContext(
        ctx.trace_id,
        ctx.span_id,
        ctx.is_remote,
        TraceFlags(int(ctx.trace_flags) & 1),
        TraceState(),
    )


def normalize(span):
    # Reconstruct: never forward arbitrary resource/scope/name/status/events/links.
    attrs = {
        k: v
        for k, choices in ALLOWED.items()
        if type(v := (span.attributes or {}).get(k)) is str and v in choices
    }
    attrs["fb.schema"] = SCHEMA
    return ReadableSpan(
        name="external.operation",
        context=clean_context(span.context),
        parent=clean_context(span.parent),
        kind=span.kind,
        start_time=span.start_time,
        end_time=span.end_time,
        status=Status(span.status.status_code),
        attributes=attrs,
        events=(),
        links=(),
        resource=Resource({"service.name": "external-agent"}),
        instrumentation_scope=InstrumentationScope("forgebench.external", "0.1.0"),
    )


class ContentFreeExporter(SpanExporter):
    def __init__(self, downstream):
        self.downstream = downstream

    def export(self, spans):
        return self.downstream.export(tuple(normalize(s) for s in spans))

    def shutdown(self):
        self.downstream.shutdown()

    def force_flush(self, timeout_millis=30000):
        return self.downstream.force_flush(timeout_millis)
