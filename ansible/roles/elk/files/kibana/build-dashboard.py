#!/usr/bin/env python3
"""Writes ledger-dashboard.ndjson: the Kibana data view, panels and dashboard for the ledger.

Edit this file, run it (python3 build-dashboard.py), commit both. "make elk" loads the result into
Kibana (the kibana-setup Job imports it with overwrite=true).

Panels (the plan's final dashboard):
  transfers per minute, failures, duplicate retries blocked, 429s per tenant,
  violations by version, plus latency p50/p99 and the newest request lines.
"""
import json
import pathlib

DATA_VIEW = "ledger-logs"
REQUESTS = 'event.dataset : "ledger.request"'
TRANSFERS_OK = REQUESTS + ' and ledger.operation : "TRANSFER" and ledger.result : "OK" and ledger.replayed : false'
VIOLATIONS_FOUND = 'event.dataset : "ledger.reconciler" and event.action : "violation-found"'


def count(label):
    return {"label": label, "customLabel": True, "dataType": "number", "operationType": "count",
            "sourceField": "___records___", "isBucketed": False, "scale": "ratio", "params": {"emptyAsNull": False}}


def percentile(label, field, pct):
    return {"label": label, "customLabel": True, "dataType": "number", "operationType": "percentile",
            "sourceField": field, "isBucketed": False, "scale": "ratio", "params": {"percentile": pct}}


def terms(label, field, size=10):
    return {"label": label, "customLabel": True, "dataType": "string", "operationType": "terms",
            "sourceField": field, "isBucketed": True, "scale": "ordinal",
            "params": {"size": size, "orderBy": {"type": "column", "columnId": "count"}, "orderDirection": "desc",
                       "otherBucket": True, "missingBucket": False, "parentFormat": {"id": "terms"}}}


def per_minute():
    return {"label": "@timestamp", "dataType": "date", "operationType": "date_histogram", "sourceField": "@timestamp",
            "isBucketed": True, "scale": "interval",
            "params": {"interval": "1m", "includeEmptyRows": True, "dropPartials": False}}


def lens(id_, title, description, vis_type, columns, order, visualization, query):
    return {
        "id": id_, "type": "lens", "typeMigrationVersion": "8.9.0", "coreMigrationVersion": "8.8.0",
        "attributes": {
            "title": title, "description": description, "visualizationType": vis_type,
            "state": {
                "datasourceStates": {"formBased": {"layers": {"layer1": {
                    "columns": columns, "columnOrder": order, "incompleteColumns": {}}}}},
                "visualization": visualization,
                "query": {"query": query, "language": "kuery"},
                "filters": [],
            },
        },
        "references": [{"type": "index-pattern", "id": DATA_VIEW, "name": "indexpattern-datasource-layer-layer1"}],
    }


def metric(id_, title, description, label, query):
    return lens(id_, title, description, "lnsMetric", {"count": count(label)}, ["count"],
                {"layerId": "layer1", "layerType": "data", "metricAccessor": "count"}, query)


def bars(id_, title, description, split_label, split_field, query, metric_label="Requests"):
    return lens(id_, title, description, "lnsXY",
                {"split": terms(split_label, split_field), "time": per_minute(), "count": count(metric_label)},
                ["split", "time", "count"],
                {"preferredSeriesType": "bar_stacked", "legend": {"isVisible": True, "position": "right"},
                 "valueLabels": "hide",
                 "layers": [{"layerId": "layer1", "layerType": "data", "seriesType": "bar_stacked",
                             "xAccessor": "time", "splitAccessor": "split", "accessors": ["count"]}]},
                query)


def latency(id_):
    columns = {"time": per_minute(),
               "p50": percentile("p50", "event.duration", 50),
               "p99": percentile("p99", "event.duration", 99)}
    return lens(id_, "API latency p50 / p99", "Time from request to response, measured inside the API.",
                "lnsXY", columns, ["time", "p50", "p99"],
                {"preferredSeriesType": "line", "legend": {"isVisible": True, "position": "right"},
                 "valueLabels": "hide",
                 "layers": [{"layerId": "layer1", "layerType": "data", "seriesType": "line",
                             "xAccessor": "time", "accessors": ["p50", "p99"]}]},
                REQUESTS)


objects = [
    # Data view over the daily indices. event.duration is in nanoseconds (ECS): show milliseconds.
    {"id": DATA_VIEW, "type": "index-pattern", "typeMigrationVersion": "8.0.0", "coreMigrationVersion": "8.8.0",
     "attributes": {"title": "ledger-logs-*", "name": "Ledger logs", "timeFieldName": "@timestamp",
                    "fieldFormatMap": json.dumps({"event.duration": {"id": "duration", "params": {
                        "inputFormat": "nanoseconds", "outputFormat": "asMilliseconds", "outputPrecision": 1}}})},
     "references": []},

    metric("ledger-transfers-completed", "Transfers completed",
           "Transfers that moved money (not replays, not refused).", "Transfers", TRANSFERS_OK),
    metric("ledger-replays-blocked", "Duplicate retries blocked",
           "Requests repeated with an Idempotency-Key already used: answered from the ledger, no money moved.",
           "Idempotent replays", REQUESTS + " and ledger.replayed : true"),
    metric("ledger-requests-refused", "Failures",
           "Requests answered with an error (4xx/5xx): bad input, insufficient funds, bad key, rate limited.",
           "Refused", REQUESTS + " and http.response.status_code >= 400"),
    metric("ledger-violations-found", "Ledger violations found",
           "Broken ledger rules the reconciler found (each is blamed on the version that wrote it).",
           "Violations", VIOLATIONS_FOUND),

    bars("ledger-transfers-by-tenant", "Transfers per minute, by tenant",
         "Money-moving transfers per tenant.", "Tenant", "tenant.slug", TRANSFERS_OK, "Transfers"),
    bars("ledger-requests-by-result", "API requests per minute, by result",
         "OK, or the error code: INSUFFICIENT_FUNDS, UNAUTHORIZED, RATE_LIMITED, ...",
         "Result", "ledger.result", REQUESTS),
    bars("ledger-429-by-tenant", "429s per tenant",
         "Requests refused by the per-tenant rate limiter. Each tenant has its own bucket.",
         "Tenant", "tenant.slug", REQUESTS + " and ledger.rate_limited : true", "429 responses"),
    bars("ledger-violations-by-version", "Violations by version",
         "Ledger rules broken per minute, by the app version (git commit) that wrote the bad data.",
         "Version", "ledger.violation.app_version", VIOLATIONS_FOUND, "Violations"),
    latency("ledger-latency"),

    {"id": "ledger-latest-requests", "type": "search", "typeMigrationVersion": "8.0.0",
     "coreMigrationVersion": "8.8.0",
     "attributes": {
         "title": "Ledger API requests (newest first)", "description": "",
         "columns": ["tenant.slug", "ledger.operation", "ledger.amount_paise", "ledger.fee_paise",
                     "ledger.result", "ledger.replayed", "http.response.status_code", "service.version"],
         "sort": [["@timestamp", "desc"]],
         "kibanaSavedObjectMeta": {"searchSourceJSON": json.dumps({
             "query": {"query": REQUESTS, "language": "kuery"}, "filter": [],
             "indexRefName": "kibanaSavedObjectMeta.searchSourceJSON.index"})}},
     "references": [{"name": "kibanaSavedObjectMeta.searchSourceJSON.index", "type": "index-pattern",
                     "id": DATA_VIEW}]},
]

#            panel, type,     saved object id,                 x,  y,  w,  h
PANELS = [
    ("p1", "lens", "ledger-transfers-completed", 0, 0, 12, 7),
    ("p2", "lens", "ledger-replays-blocked", 12, 0, 12, 7),
    ("p3", "lens", "ledger-requests-refused", 24, 0, 12, 7),
    ("p4", "lens", "ledger-violations-found", 36, 0, 12, 7),
    ("p5", "lens", "ledger-transfers-by-tenant", 0, 7, 24, 13),
    ("p6", "lens", "ledger-requests-by-result", 24, 7, 24, 13),
    ("p7", "lens", "ledger-429-by-tenant", 0, 20, 24, 13),
    ("p8", "lens", "ledger-violations-by-version", 24, 20, 24, 13),
    ("p9", "lens", "ledger-latency", 0, 33, 48, 12),
    ("p10", "search", "ledger-latest-requests", 0, 45, 48, 18),
]

objects.append({
    "id": "ledger-overview", "type": "dashboard", "typeMigrationVersion": "8.9.0", "coreMigrationVersion": "8.8.0",
    "attributes": {
        "title": "Payments Ledger",
        "description": "Per-request JSON logs and reconciler findings from the ledger API "
                       "(Filebeat -> Logstash -> Elasticsearch).",
        "timeRestore": True, "timeFrom": "now-30m", "timeTo": "now",
        "refreshInterval": {"pause": False, "value": 10000},
        "panelsJSON": json.dumps([{
            "type": t, "panelIndex": i, "gridData": {"x": x, "y": y, "w": w, "h": h, "i": i},
            "embeddableConfig": {"enhancements": {}}, "panelRefName": "panel_" + i}
            for i, t, _, x, y, w, h in PANELS]),
        "optionsJSON": json.dumps({"useMargins": True, "syncColors": False, "syncCursor": True,
                                   "syncTooltips": False, "hidePanelTitles": False}),
        "kibanaSavedObjectMeta": {"searchSourceJSON": json.dumps(
            {"query": {"query": "", "language": "kuery"}, "filter": []})},
    },
    "references": [{"name": i + ":panel_" + i, "type": t, "id": ref} for i, t, ref, *_ in PANELS],
})

out = pathlib.Path(__file__).with_name("ledger-dashboard.ndjson")
out.write_text("".join(json.dumps(o, separators=(",", ":")) + "\n" for o in objects))
print(f"wrote {len(objects)} objects to {out}")
