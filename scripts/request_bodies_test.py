import sqlite3
import unittest
import zlib
from backfill_reasoning_effort import effort_from_body
from request_bodies import captured_body


class RequestBodiesTest(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.record = {'id': 'one'}

    def test_inline_and_absent_fields_in_legacy_database(self):
        self.record['requestBody'] = 'preview'
        self.assertEqual(captured_body(self.db, self.record, 'requestBody'), 'preview')
        self.assertIsNone(captured_body(self.db, self.record, 'upstreamRequestBody'))

    def test_shared_chunks_and_incomplete_stream(self):
        self.db.execute('CREATE TABLE request_body_chunks(request_id,fields,seq,data)')
        text = '{"reasoning":{"effort":"medium"},"input":"你好🙂"}'
        data = zlib.compress(text.encode())
        add = "INSERT INTO request_body_chunks VALUES('one','requestBody,upstreamRequestBody',?,?)"
        self.db.execute(add, (0, data[:2]))
        with self.assertRaises(ValueError):
            captured_body(self.db, self.record, 'requestBody')
        self.db.execute(add, (1, data[2:]))
        self.assertEqual(captured_body(self.db, self.record, 'requestBody'), text)
        self.assertEqual(effort_from_body(captured_body(self.db, self.record, 'upstreamRequestBody')), 'medium')
        self.assertIsNone(captured_body(self.db, self.record, 'responseBody'))
        self.record['requestBody'] = 'preview'
        self.assertEqual(captured_body(self.db, self.record, 'requestBody'), 'preview')


if __name__ == '__main__':
    unittest.main()
