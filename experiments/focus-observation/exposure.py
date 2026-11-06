"""Durable evaluation exposure, recorded before inference rather than after success.

This local ledger prevents accidental reuse, not deliberate deletion of history.
Group and decoded-pixel identities must come from the reviewed manifest; it
cannot discover unknown visual relatives or certify independent human labels.
"""
from __future__ import annotations

from datetime import datetime, timezone
import json
from pathlib import Path
import sqlite3
import uuid


IDENTITIES = {
    'sampleId': 'sample', 'parentSampleId': 'sample',
    'sourceSampleId': 'sample', 'originalSampleId': 'sample',
    'sha256': 'file-sha', 'parentSha256': 'file-sha',
    'sourceSha256': 'file-sha', 'sourceImageSha256': 'file-sha', 'originalSha256': 'file-sha',
    'boardSha256': 'file-sha', 'sourceBoardSha256': 'file-sha',
    'decodedRgbSha256': 'rgb-sha', 'groupId': 'group', 'componentId': 'group',
    'familyId': 'family',
}


def identities(rows):
    if not rows or any(not r.get('sampleId') or not r.get('sha256') for r in rows):
        raise ValueError('Exposure requires nonempty samples with IDs and image hashes')
    if len({r['sampleId'] for r in rows}) != len(rows):
        raise ValueError('Duplicate exposure sample ID')
    if any(not (r.get('groupId') or r.get('componentId')) for r in rows):
        raise ValueError('Exposure requires reviewed group identity')
    result = set()
    for row in rows:
        for field, namespace in IDENTITIES.items():
            value = row.get(field)
            if value is not None:
                if not isinstance(value, str) or not value:
                    raise ValueError('Invalid exposure identity')
                result.add((namespace, value))
    return sorted(result)


def record_exposure(path, rows, *, diagnostic, provenance, historical=False):
    """Atomically reject reuse or reserve the entire batch before model inference.

    Diagnostic calls also record exposure. Failed/interrupted evaluation never
    frees a reservation. SQLite serializes competing first-use attempts.
    """
    tokens = identities(rows)
    if historical and not diagnostic:
        raise ValueError('Historical exposure can only be recorded as diagnostic')
    if not diagnostic and any(r.get('exposure', {}).get('eligibleForIndependentFinalTest') is not True
                              for r in rows):
        raise ValueError('Evaluation manifest is not declared previously unexposed')
    if not isinstance(provenance, dict) or not provenance:
        raise ValueError('Exposure provenance is required')
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    event_id = uuid.uuid4().hex
    with sqlite3.connect(path, timeout=10, isolation_level=None) as connection:
        connection.execute('PRAGMA synchronous=FULL')
        connection.execute('BEGIN IMMEDIATE')
        try:
            connection.execute('CREATE TABLE IF NOT EXISTS events '
                               '(event_id TEXT PRIMARY KEY, timestamp_utc TEXT NOT NULL, '
                               'diagnostic INTEGER NOT NULL, provenance TEXT NOT NULL)')
            connection.execute('CREATE TABLE IF NOT EXISTS identities '
                               '(namespace TEXT NOT NULL, value TEXT NOT NULL, event_id TEXT NOT NULL, '
                               'PRIMARY KEY(namespace, value, event_id))')
            previous = set()
            for namespace, value in tokens:
                previous.update(r[0] for r in connection.execute(
                    'SELECT event_id FROM identities WHERE namespace=? AND value=?', (namespace, value)))
            if previous and not diagnostic:
                raise ValueError('Evaluation source was previously exposed; use --diagnostic. '
                                 f'Prior event count: {len(previous)}')
            connection.execute('INSERT INTO events VALUES (?, ?, ?, ?)',
                               (event_id, datetime.now(timezone.utc).isoformat(), int(diagnostic),
                                json.dumps({**provenance, 'historicalBackfill': historical},
                                           ensure_ascii=False, allow_nan=False)))
            connection.executemany('INSERT INTO identities VALUES (?, ?, ?)',
                                   [(namespace, value, event_id) for namespace, value in tokens])
            connection.execute('COMMIT')
        except BaseException:
            connection.execute('ROLLBACK')
            raise
    return {'eventId': event_id, 'ledger': str(path.resolve()), 'diagnostic': diagnostic,
            'previousEventCount': len(previous), 'sampleCount': len(rows),
            'recordedBeforeInference': not historical, 'historicalBackfill': historical,
            'scope': 'Local reuse guard; not proof of independent data or labels'}
