"""Call every Trial Conduct MCP tool once against the loaded synthetic study and print a short result.
Usage: ARCADEDB_PASSWORD=... CT_AS_OF=2026-11-27 python agent/smoke_test.py
"""
import json, sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
import ct_mcp_server as S

subj = S.one("""MATCH (s:StudySubject)-[:SUBJECT_STATUS]->(:SubjectStatus {code: 'ENROLLED'}), (o:VisitOccurrence)-[:FOR_SUBJECT]->(s)
                WITH s, count(o) AS n ORDER BY n DESC RETURN s.subjectKey AS k LIMIT 1""")["k"]
val = S.one("""MATCH (iv:ItemValue)-[:VALUE_FOR]->(i {oid: 'I.SYSBP'}) WHERE toFloat(iv.value) > 220
               MATCH (fi)-[:HAS_ITEM_VALUE]->(iv), (fi)-[:COLLECTED_AT]->(o)-[:FOR_SUBJECT]->(s), (o)-[:OCCURRENCE_OF]->(v)
               RETURN s.subjectKey AS s, v.oid AS v LIMIT 1""")
CASES = [("describe_model", {}), ("find", {"text": "Synthetic Neurology Site 3"}), ("study_overview", {}),
         ("schedule_of_activities", {}), ("subject_timeline", {"subject": subj}), ("visits_due", {"site": "S03", "days_ahead": 14}),
         ("site_scorecard", {}), ("explain_value", {"subject": val["s"], "visit": val["v"], "item": "I.SYSBP"}),
         ("adverse_events", {"serious_only": True}), ("adverse_events", {"subject": subj}), ("safety_reporting_status", {}),
         ("deviation_log", {"site": "S03"}), ("subject_dosing", {"subject": subj}), ("drug_accountability", {}),
         ("drug_accountability", {"lot": "LOT-DS50-1"}), ("run_rule_checks", {"limit": 2}), ("read_query", {"cypher": "MATCH (s:StudySubject) RETURN count(s) AS subjects"})]
fails = 0
for name, args in CASES:
    try:
        out = getattr(S, name)(**args)
        txt = json.dumps(out, default=str)
        ok = "error" not in out
        print(f"[{'ok' if ok else 'ERR'}] {name}({args}) -> {len(txt)} chars\n    {txt[:400]}\n")
        fails += not ok
    except Exception as e:  # noqa
        fails += 1
        print(f"[FAIL] {name}({args}): {type(e).__name__}: {e}\n")
print("all tools ran" if not fails else f"{fails} tool(s) failed")
sys.exit(1 if fails else 0)
