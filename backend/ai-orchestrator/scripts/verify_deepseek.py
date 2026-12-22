"""Check a local DeepSeek key and run opt-in verification on synthetic data."""

import argparse
import os
import subprocess
import sys
from pathlib import Path

import httpx
from dotenv import dotenv_values

ROOT = Path(__file__).resolve().parents[1]


def choose_model(available: set[str], requested: str | None, configured: str) -> str:
    """Honor an explicit model; otherwise prefer the configured or current Flash model."""
    if requested:
        name = requested.removeprefix("deepseek/")
        if name not in available:
            raise ValueError("The requested model is not listed for this account")
        return f"deepseek/{name}"
    for name in (configured.removeprefix("deepseek/"), "deepseek-flash"):
        if name in available:
            return f"deepseek/{name}"
    raise ValueError("No default model is available; specify --model using an account-listed model")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check-only", action="store_true", help="Check authentication, model names, and balance")
    parser.add_argument("--model", help="Optional DeepSeek model ID; no key is accepted on the command line")
    scenarios = {
        "progress": "progress-progress", "missing_history": "missing_history-progress",
        "knowledge": "knowledge-knowledge", "untrusted_source": "untrusted_source-knowledge",
        "missing_source": "missing_source-knowledge", "risk": "risk-risk",
        "planning": "planning-planning", "advice_only": "advice_only-planning",
    }
    parser.add_argument("--scenario", default="all", choices=["all", *scenarios, "stream"])
    args = parser.parse_args(argv)
    local = dotenv_values(ROOT / ".env.live", encoding="utf-8")
    key = os.environ.get("DEEPSEEK_API_KEY") or local.get("DEEPSEEK_API_KEY")
    if not key or not key.strip():
        print("DeepSeek key is missing. Set DEEPSEEK_API_KEY in the local .env.live file.")
        return 2
    key = key.strip()
    requested = args.model or os.environ.get("DEEPSEEK_MODEL") or local.get("DEEPSEEK_MODEL")
    try:
        response = httpx.get(
            "https://api.deepseek.com/models", headers={"Authorization": f"Bearer {key}"}, timeout=20,
        )
        response.raise_for_status()
        available = {item["id"] for item in response.json()["data"]}
    except httpx.HTTPStatusError as error:
        print(f"DeepSeek authentication/model-list check failed: HTTP {error.response.status_code}.")
        return 2
    except (httpx.HTTPError, ValueError, KeyError, TypeError):
        print("Could not retrieve the DeepSeek model list. Check network access and retry.")
        return 2

    import yaml

    configured = yaml.safe_load((ROOT / "config/models.yaml").read_text(encoding="utf-8"))["roles"]["agent"]["primary"]
    print("Account-listed models: " + ", ".join(sorted(available)))
    try:
        selected = choose_model(available, requested, configured)
    except ValueError as error:
        print(str(error))
        return 2
    print("Selected verification model: " + selected)
    print("The shared models.yaml is unchanged.")
    try:
        balance = httpx.get(
            "https://api.deepseek.com/user/balance", headers={"Authorization": f"Bearer {key}"}, timeout=20,
        )
        balance.raise_for_status()
        available_balance = balance.json()["is_available"]
    except (httpx.HTTPError, ValueError, KeyError, TypeError):
        print("Could not verify API balance; no generation tests were started.")
        return 2
    if available_balance is not True:
        print("DeepSeek API balance is insufficient; no generation tests were started.")
        return 2
    print("API balance check passed; amount omitted.")
    if args.check_only:
        return 0

    env = os.environ.copy()
    env.update({
        "DEEPSEEK_API_KEY": key, "DEEPSEEK_MODEL": selected, "RUN_LIVE_MODEL_TESTS": "1",
        "LITELLM_LOCAL_MODEL_COST_MAP": "True", "LITELLM_LOG": "ERROR", "PYTHONUTF8": "1",
        "PYTHONUNBUFFERED": "1",
    })
    print("Running real model checks with synthetic tools. Provider tokens will be consumed.", flush=True)
    report_dir = ROOT / "reports/deepseek"
    report_dir.mkdir(parents=True, exist_ok=True)
    test_target = "tests/test_agent_prompts_live.py"
    if args.scenario == "stream":
        test_target += "::test_real_summarizer_stream_records_usage"
    elif args.scenario != "all":
        test_target += f"::test_real_prompt_with_synthetic_tools[{scenarios[args.scenario]}]"
    command = [
        sys.executable, "-X", "utf8", "-m", "pytest", "-vv", "--tb=short",
        test_target,
    ]
    with (report_dir / "latest.log").open("w", encoding="utf-8") as log, subprocess.Popen(
        command, cwd=ROOT, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        text=True, encoding="utf-8", errors="replace",
    ) as process:
        assert process.stdout is not None
        for line in process.stdout:
            safe_line = line.replace(key, "[REDACTED]")
            print(safe_line, end="", flush=True)
            log.write(safe_line)
        return process.wait()


if __name__ == "__main__":
    raise SystemExit(main())
