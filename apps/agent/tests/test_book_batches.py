from loreatlas_agent.batching import plan_batches


def test_ten_thousand_paragraphs_resume_chapter_37_without_loss():
    chapters = tuple(tuple("The library has 5 maps. " * 3 for _ in range(100)) for _ in range(100))
    chapters = (
        *chapters[:36],
        ("One ship moved. " + "a" * 48000 + "🙂", *chapters[36][1:]),
        *chapters[37:],
    )
    whole = list(plan_batches(chapters, token_budget=1600, context_policy=40))
    resumed = list(plan_batches(chapters, token_budget=1600, context_policy=40, start_chapter=37))
    assert resumed == [b for b in whole if b.chapter >= 37]
    reconstructed = {}
    for batch in whole:
        assert len(batch.context) <= 40
        assert len(batch.pieces) <= 4
        assert sum(len(p.text.encode()) for p in batch.pieces) + len(batch.context.encode()) <= 1600
        for piece in batch.pieces:
            key = (batch.chapter, piece.block)
            before = reconstructed.get(key, "")
            assert piece.start == len(before)
            reconstructed[key] = before + piece.text
    assert len(reconstructed) == 10000
    assert all(text == chapters[c][n] for (c, n), text in reconstructed.items())


def test_context_changes_only_local_batches():
    chapters = [["a" * 1000, "b" * 1000], ["c" * 1000]]
    before = list(plan_batches(chapters, token_budget=1300, context_policy=50))
    chapters[0][0] = "a" * 999 + "q"
    after = list(plan_batches(chapters, token_budget=1300, context_policy=50))
    assert len(before) == len(after) == 3
    assert before[0] != after[0]
    assert before[1].context != after[1].context
    assert before[2] == after[2]
