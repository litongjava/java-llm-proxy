"""Codex wire shapes only. All values are synthetic; no credentials or recordings needed."""
import json


def wire(kind, **fields):
    # Keep non-canonical spacing, UTF-8 and escapes so a JSON rewrite fails byte comparison.
    return json.dumps({'type': kind, **fields}, ensure_ascii=False, separators=(', ', ' : ')).encode()


PRELUDE = [wire('codex.rate_limits', rate_limits={'allowed': True, 'limit_reached': False,
                'primary': {}, 'secondary': {}}, credits={}, additional_rate_limits=[], code_review_rate_limits={},
                plan_type=None, promo=None), wire('codex.response.metadata', headers={'x-example': 'one'})]
START = PRELUDE + [wire('response.' + kind, sequence_number=i, safety_buffering=False,
                         response={'id': 'example', 'object': 'response', 'status': 'in_progress', 'output': []})
                   for i, kind in enumerate(('created', 'in_progress'))]
META = wire('response.metadata', metadata={}, response_id='example', sequence_number=11)
TIMING = wire('responsesapi.websocket_timing', timing_metrics={'response_id': 'example', 'num_engine_calls': 1})
REASONING = {'type': 'reasoning', 'id': 'example-reason', 'encrypted_content': 'opaque', 'summary': []}
COMPACTION = {'type': 'compaction', 'encrypted_content': 'opaque-window'}


def sequences(usage):
    def end(status='completed', output=None):
        return wire('response.' + status, sequence_number=12, safety_buffering=False,
                    response={'id': 'example', 'status': status, 'output': output or [], 'usage': usage})

    def item(kind, value, index=0):
        return wire('response.output_item.' + kind, output_index=index, item=value)

    part = {'type': 'summary_text', 'text': 'Synthetic'}
    reasoning = [item('added', REASONING), wire('response.reasoning_summary_part.added', part=part, summary_index=0),
                 wire('response.reasoning_summary_text.delta', delta='Synthetic', obfuscation=''),
                 wire('response.reasoning_summary_text.done', text='Synthetic'),
                 wire('response.reasoning_summary_part.done', part=part, summary_index=0), item('done', REASONING)]
    tool = {'type': 'function_call', 'name': 'example', 'call_id': 'example-call', 'arguments': '{}'}
    call = [item('added', tool, 1), wire('response.function_call_arguments.delta', delta='{'),
            wire('response.function_call_arguments.delta', delta='}'),
            wire('response.function_call_arguments.done', arguments='{}'), item('done', tool, 1)]
    message = {'type': 'message', 'role': 'assistant', 'content': []}
    text = [item('added', message), wire('response.content_part.added', part={'type': 'output_text'}),
            wire('response.output_text.delta', delta=' α\n'), META, wire('response.output_text.done', text=' α\n'),
            wire('response.content_part.done', part={'type': 'output_text'}), item('done', message)]
    return {
        # Observed ordering, including metadata interleaved with output and timing before completion.
        'text': START + text + [TIMING, end()],
        'reasoning-tool': START + reasoning + call + [META, TIMING, end(output=[REASONING, tool])],
        'tool': START + call + [META, TIMING, end(output=[tool])],
        'error': START + reasoning[:1] + [wire('error', status=400, error={'code': 'example', 'message': 'test'})],
        # Additional contract cases not present in the source traces.
        'incomplete': START + text + [TIMING, end('incomplete')],
        'compaction': START + [item('added', COMPACTION), item('done', COMPACTION), META, TIMING,
                               end(output=[REASONING, COMPACTION])],
        'limit': PRELUDE + [wire('error', status=400, error={'code': 'websocket_connection_limit_reached'})],
        'protocol-error': PRELUDE + [wire('error', status=400, error={'code': 'protocol_error'})],
        'failed': PRELUDE + [wire('response.failed', status_code=422, response={'error': {'message': 'test'}})],
        'scalar-error': PRELUDE + [wire('error', status=400, error='example')],
        'extension': PRELUDE + [wire('vendor.future'), wire('response.future.done'), wire('ping'), b'{"heartbeat":1}']
                     + START[2:] + [wire('codex.future'), wire('response.future'), end()],
    }
