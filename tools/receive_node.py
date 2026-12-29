"""Local ATVSX receiver: python3 receive_node.py PORT SESSION REF NEW_FILE [EXPECTED_SHA256]
Requires an active named session, a ref from node-list and explicit permission to export.
Supply the ATVSX app token only via the hidden TTY prompt (never a GitHub token).
Creates an Android export too. Its file persists after the short lease expires.
Never opens a remote URL or retries an export. A digest verifies observed bytes only.
"""
import getpass, hashlib, http.client, json, os, pathlib, re, sys, tempfile


def receive(call, ref, target, expected=None):
    if os.path.lexists(target):
        raise FileExistsError()
    request = dict(op='node-export', ref=ref)
    if expected is not None:
        request['expected'] = expected
    info = json.loads(call(request))['data']
    ticket = info['ticket']
    try:
        size, block = info['bytes'], info['block']
        if not 0 < size <= 12582912 or block != 262144:
            raise ValueError()
        md = hashlib.sha256()
        with tempfile.TemporaryDirectory(dir=target.parent) as folder:
            part = pathlib.Path(folder, 'part')
            with part.open('xb') as stream:
                for pos in range(0, size, block):
                    for attempt in range(2):
                        try:
                            piece = call(dict(op='read', ticket=ticket, offset=str(pos)))
                            if len(piece) != min(block, size-pos):
                                raise IOError()
                            break
                        except (OSError, http.client.HTTPException):
                            if attempt:
                                raise
                    stream.write(piece)
                    md.update(piece)
                stream.flush()
                os.fsync(stream.fileno())
            digest = md.hexdigest()
            if digest != info['sha256'] or (expected is not None and digest != expected):
                raise ValueError()
            with part.open('rb') as src:
                check = hashlib.sha256()
                for chunk in iter(lambda: src.read(65536), b''):
                    check.update(chunk)
            if check.hexdigest() != digest:
                raise ValueError()
            os.link(part, target)  # atomic, fails closed on collision or unsupported FS
            return dict(bytes=size, sha256=digest, matchedExpected=expected is not None)
    finally:
        try:
            call(dict(op='close', ticket=ticket))
        except Exception:
            pass


def self_test():
    data = '汉字🚀\r\n'.encode()*50000
    digest = hashlib.sha256(data).hexdigest()
    offsets = []
    def mock(req):
        if req['op'] == 'node-export':
            return json.dumps({'data':dict(ticket='mock', bytes=len(data), block=262144, sha256=digest)})
        if req['op'] == 'read':
            i = int(req['offset']); offsets.append(i)
            if len(offsets) == 2:
                raise TimeoutError()
            return data[i:i+262144]
    with tempfile.TemporaryDirectory() as folder:
        path = pathlib.Path(folder, 'a')
        assert receive(mock, 'ref', path, digest)['matchedExpected']
        assert offsets == [0, 262144, 262144, 524288] and path.read_bytes() == data
        try:
            receive(mock, 'ref', path)
            raise AssertionError()
        except FileExistsError:
            pass
        path.unlink()
        try:
            receive(mock, 'ref', path, '0'*64)
            raise AssertionError()
        except ValueError:
            assert not path.exists()
    print('receiver offline checks passed')


def main():
    if len(sys.argv) not in (5, 6) or not sys.stdin.isatty():
        sys.exit(__doc__)
    port, sid, ref, path = sys.argv[1:5]
    expected = sys.argv[5] if len(sys.argv) == 6 else None
    if not re.fullmatch('[A-Za-z0-9_.:-]{1,64}', sid) or sid == 'default':
        sys.exit('Named ATVSX session required')
    token = getpass.getpass('ATVSX app token: ')
    def call(req):
        c = http.client.HTTPConnection('127.0.0.1', int(port), timeout=12)
        try:
            c.request('POST', '/v1/node-transfer', json.dumps(req).encode(),
                      {'Authorization':'Bearer '+token, 'X-VScreen-Session':sid, 'Content-Type':'application/json'})
            r = c.getresponse()
            if r.status != 200:
                raise ValueError()
            return r.read(262145)
        finally:
            c.close()
    print(json.dumps(receive(call, ref, pathlib.Path(path), expected)))


if __name__ == '__main__':
    if sys.argv[1:] == ['--self-test']:
        self_test()
    else:
        try:
            main()
        except Exception:
            sys.exit('Transfer failed. Check session, reference, digest and destination. Do not blindly repeat export.')
