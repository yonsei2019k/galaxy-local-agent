"""Compare Hermes and the ZipHap core on one synthetic task and one installed model."""
import argparse
from functools import partial
import json
from pathlib import Path
import time

import hermes_tool_recovery as hermes
import scenario_eval as ziphap


class ListingFixture:
    def __init__(self, _case):
        pass

    def execute(self, tool, arguments):
        role, result = hermes.observe(tool, arguments)
        return ("FAILED" if "error" in result else "VERIFIED"), {"observedSource": role, **result}


def compare(source, python, java, model):
    llm = ziphap.quick.llm
    llm.MODEL = model
    health = llm.call("/v1/health", timeout=5)
    if llm.worker_state(health):
        raise llm.WorkerError("RESIDENT_MODEL_ALREADY_IN_USE")
    loaded = False
    try:
        llm.ensure_loaded()
        loaded = True
        start = time.monotonic()
        hermes_result = hermes.run(source, python, partial(hermes.local_model_decision, llm.generate))
        hermes_result["seconds"] = round(time.monotonic() - start, 2)
        bridge = ziphap.Bridge(java)
        try:
            case = {"id": "shared-lodging-fallback", "request": hermes.REQUEST,
                    "offered": sorted(hermes.VALID_TOOLS), "readOnly": True,
                    "tool_groups": [[hermes.READ], [hermes.SEARCH]], "max_rounds": 6}
            catalog = bridge.ask("catalog", offered=case["offered"], readOnly=True)["data"]
            result = ziphap.run_case(case, bridge, llm.generate, catalog, fixture_factory=ListingFixture)
        finally:
            bridge.close()
        sources = [step["result"]["observedSource"] for step in result["steps"]]
        verified = hermes.grounded_answer(result["final"] or "")
        return {"model": model, "scope": "paired_local_model_synthetic_lodging", "hermes": hermes_result,
                "ziphap": {"observedTools": sources, "verifiedAnswer": verified, "seconds": result["seconds"],
                           "status": result.get("status"), "error": result.get("error"),
                           "rejections": [r.get("error") or (r.get("data") or {}).get("reason")
                                          for r in result["rejections"]],
                           "passed": verified and sources == ["primary", "search", "alternate"]}}
    finally:
        if loaded:
            health = llm.call("/v1/health", timeout=5)
            if llm.worker_state(health).get("modelId") == model:
                llm.call("/v1/llm/unload", {}, timeout=45)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hermes-source", required=True, type=Path)
    parser.add_argument("--hermes-python", required=True, type=Path)
    parser.add_argument("--java", required=True, type=Path)
    parser.add_argument("--model", default="gemma-e4b")
    args = parser.parse_args()
    report = compare(args.hermes_source.resolve(), args.hermes_python.resolve(), args.java, args.model)
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
