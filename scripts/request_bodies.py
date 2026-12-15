"""Read one recorded field for offline tools, including shared SQLite chunks."""
import zlib


def captured_body(db, record, field):
    # Keep existing inline values (including sanitized media previews) in these tools.
    if record.get(field) is not None:
        return record[field]
    if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='request_body_chunks'").fetchone():
        return None
    rows = db.execute("""SELECT seq,data FROM request_body_chunks
        WHERE request_id=? AND instr(',' || fields || ',', ',' || ? || ',') > 0 ORDER BY seq""",
        (record['id'], field))
    decoder = zlib.decompressobj()
    body = bytearray()
    count = 0
    for seq, data in rows:
        if seq != count:
            raise ValueError('Missing request body chunk')
        count += 1
        body.extend(decoder.decompress(data))
    if not count:
        return None
    if not decoder.eof or decoder.unused_data:
        raise ValueError('Incomplete request body')
    return body.decode('utf-8')
