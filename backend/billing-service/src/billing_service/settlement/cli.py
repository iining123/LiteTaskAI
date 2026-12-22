"""Run with python -m billing_service.settlement.cli [--fix]."""

import argparse
import asyncio

from billing_service.container import build_container
from billing_service.settings import Settings


async def run(fix):
    container = build_container(Settings())
    try:
        await container.policies.start()
        print(await container.settlements.reconcile(fix))
    finally:
        await container.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Compare or rebuild billing counters from the ledger")
    parser.add_argument("--fix", action="store_true")
    asyncio.run(run(parser.parse_args().fix))
