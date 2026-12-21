"""Chapter-local planning. One UTF-8 byte reserves one input token conservatively.

Callers reserve their prompt, glossary and output window before setting token_budget.
Offsets are Python string indices within a single source paragraph, never public anchors.
"""

import re
from collections.abc import Iterator, Sequence
from dataclasses import dataclass, field


@dataclass(frozen=True, slots=True)
class Piece:
    block: int
    start: int
    text: str = field(repr=False)


@dataclass(frozen=True, slots=True)
class Batch:
    chapter: int
    context: str = field(repr=False)
    pieces: tuple[Piece, ...] = field(repr=False)


def _split(text: str, budget: int, terms: re.Pattern | None) -> Iterator[tuple[int, str]]:
    """Prefer complete sentences and whitespace, then break at a Unicode scalar."""
    names = terms.finditer(text) if terms else iter(())
    name = next(names, None)
    start = 0
    while start < len(text):
        head = text[start : start + budget].encode()[:budget].decode(errors="ignore")
        size = len(head)
        if not size:
            raise ValueError("No room for a scalar")
        if start + size < len(text):
            # Never turn a lone period near the start into hundreds of tiny requests.
            for boundary in (r"[.!?。！？](?:\s+|$)", r"\s+"):
                ends = [m.end() for m in re.finditer(boundary, head) if m.end() >= size // 2]
                if ends:
                    size = ends[-1]
                    break
            while name and name.end() <= start + size:
                name = next(names, None)
            if name and name.start() < start + size:
                # A multi-word name can straddle both a whitespace break and the byte limit.
                edge = name.end() if name.end() <= start + len(head) else name.start()
                if edge <= start:
                    raise ValueError("No room for a term")
                size = edge - start
        yield start, head[:size]
        start += size


def plan_batches(
    document: Sequence[Sequence[str]],
    token_budget: int,
    context_policy: int = 0,
    *,
    start_chapter: int = 0,
    terms: Sequence[str] = (),
) -> Iterator[Batch]:
    """Resume at a zero-based chapter. No paragraph or context ever crosses chapters."""
    if (
        not 0 <= start_chapter <= len(document)
        or not 0 <= context_policy <= 500
        or token_budget - 4 * context_policy < 16
    ):
        raise ValueError("Invalid batch window")
    # Reserve a deterministic window so changes to nearby context cannot shift later batches.
    capacity = token_budget - 4 * context_policy
    names = [re.escape(t) for t in sorted(terms, key=len, reverse=True) if t]
    protected = re.compile("|".join(names), re.IGNORECASE) if names else None
    for chapter in range(start_chapter, len(document)):
        pieces: list[Piece] = []
        context = ""
        used = 0
        for block, text in enumerate(document[chapter]):
            if not text.strip():
                raise ValueError("Blank source")
            for offset, part in _split(text, capacity, protected):
                size = len(part.encode())
                if pieces and (
                    used + size > capacity or len(pieces) >= 4 or pieces[-1].block == block
                ):
                    yield Batch(chapter, context, tuple(pieces))
                    if context_policy:
                        context = pieces[-1].text[-context_policy:]
                    pieces = []
                    used = 0
                pieces.append(Piece(block, offset, part))
                used += size
        if pieces:
            yield Batch(chapter, context, tuple(pieces))
