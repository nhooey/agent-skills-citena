"""Clean sample module for offline Ruff smoke testing."""


def add_item(items: list[str] | None, value: str) -> list[str]:
    base = [] if items is None else list(items)
    base.append(value)
    return base
