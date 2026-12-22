"""Keep generated agent explanations English without changing source evidence."""
import json
import re

from ai_orchestrator.model_gateway.checked import OutputRejected

HAN = re.compile(r"[\u3400-\u9fff]")
QUOTED = re.compile(r'"([^"\n]+)"|“([^”\n]+)”|「([^」\n]+)」')


def english_output_check(check, messages):
    def validate(reply):
        output = check(reply)
        literals = set()

        def collect(value):
            if isinstance(value, dict):
                for item in value.values():
                    collect(item)
            elif isinstance(value, list):
                for item in value:
                    collect(item)
            elif isinstance(value, str) and HAN.search(value):
                literals.add(value)

        for message in messages:
            if message.role == 'tool':
                try:
                    collect(json.loads(message.content or '{}'))
                except (ValueError, TypeError):
                    pass
            elif message.role == 'user':
                for match in QUOTED.finditer(message.content or ''):
                    literals.add(next(part for part in match.groups() if part is not None))

        def visit(value):
            if isinstance(value, dict):
                for item in value.values():
                    visit(item)
            elif isinstance(value, list):
                for item in value:
                    visit(item)
            elif isinstance(value, str):
                remaining = value
                for literal in sorted(literals, key=len, reverse=True):
                    remaining = remaining.replace(literal, '')
                if HAN.search(remaining):
                    raise OutputRejected('Generated explanations must be in English. Preserve exact source names, quotations and explicitly requested literal values only; translate the surrounding explanation into English.')

        visit(output)
        return output

    return validate
