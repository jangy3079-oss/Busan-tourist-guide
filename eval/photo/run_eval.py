"""사진 식별 평가(#57, AI-REQ-P01·P05, NFR-P001). 실제 서버(기본 http://127.0.0.1:8080)에 사진을 올려 정답표와 비교한다.

  python eval/photo/run_eval.py [사진 폴더] [정답표 csv]   # 기본: docs/photo-eval/images, 이 폴더의 answers.csv

- 정답표: file, content_id(미등록 가게는 NOT_IN_DB), name, level, source. 기본은 이 폴더의 answers.csv
- TourAPI 사진은 docs/photo-eval/images(받은 그대로, 출처 표기는 그 폴더 README). 직접 찍은 사진은 얼굴이 없는 것만 올린다
- 각 사진을 위치 없이 / 위치 있음(정답 가게에서 남쪽 약 30m)으로 보내 반경 필터 효과를 잰다(AI-REQ-P05)
- 확정된 가게는 설명(API-P02)도 불러 시간을 잰다. 반복 횟수 EVAL_REPEAT(기본 3, NFR-P001)
- 서버는 OCR 서버(PHOTO_OCR_URL)와 함께 켜 둔다. 결과는 eval/photo/result.json. 사진·좌표는 출력하지 않는다
"""
import csv, json, mimetypes, os, sys, time, urllib.error, urllib.request, uuid
sys.stdout.reconfigure(encoding='utf-8')
HERE = os.path.dirname(os.path.abspath(__file__))
BASE = os.environ.get('EVAL_BASE', 'http://127.0.0.1:8080') + '/api/v1'
REPEAT = int(os.environ.get('EVAL_REPEAT', '3'))
OFFSET_LAT = -0.00027  # 약 30m 남쪽에서 찍었다고 가정


def call(req, timeout=60):
    t = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as f:
            return f.status, json.load(f), time.time() - t
    except urllib.error.HTTPError as e:
        return e.code, {}, time.time() - t
    except (urllib.error.URLError, TimeoutError):
        return 0, {}, time.time() - t


def match(path, lat=None, lng=None):
    b = uuid.uuid4().hex
    fields = [] if lat is None else [('lat', str(lat)), ('lng', str(lng))]
    body = b''.join(f'--{b}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode() for k, v in fields)
    name = os.path.basename(path)
    body += (f'--{b}\r\nContent-Disposition: form-data; name="image"; filename="{name}"\r\n'
             f'Content-Type: {mimetypes.guess_type(name)[0] or "image/jpeg"}\r\n\r\n').encode() + open(path, 'rb').read() + f'\r\n--{b}--\r\n'.encode()
    return call(urllib.request.Request(BASE + '/photo/match', body, {'Content-Type': f'multipart/form-data; boundary={b}'}))


def narrate(cid, match_id):
    body = json.dumps({'lang': 'ja', 'matchId': match_id}).encode()
    return call(urllib.request.Request(f'{BASE}/places/{cid}/narration', body, {'Content-Type': 'application/json'}))


def where(cid):
    s, j, _ = call(urllib.request.Request(f'{BASE}/places/{cid}?lang=ko'))
    return (j.get('lat'), j.get('lng')) if s == 200 else (None, None)


def p90(xs):
    xs = sorted(xs)
    return xs[max(0, int(len(xs) * 0.9 + 0.999) - 1)] if xs else None


def pct(a, b):
    return f'{a / b * 100:.1f}% ({a}/{b})' if b else '-'


def main():
    folder = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, '..', '..', 'docs', 'photo-eval', 'images')
    rows = list(csv.DictReader(open(sys.argv[2] if len(sys.argv) > 2 else os.path.join(HERE, 'answers.csv'), encoding='utf-8-sig')))
    rows = [r for r in rows if os.path.exists(os.path.join(folder, r['file']))]
    if not rows:
        sys.exit('정답표의 사진이 폴더에 없습니다')
    runs, match_s, narr_s = [], [], []
    for rep in range(REPEAT):
        for r in rows:
            cid, path = r['content_id'], os.path.join(folder, r['file'])
            known = cid != 'NOT_IN_DB'
            lat, lng = where(cid) if known else (None, None)
            modes = [('nogeo', None, None)] + ([('geo', lat + OFFSET_LAT, lng)] if lat is not None else [])
            for mode, la, ln in modes:
                s, j, sec = match(path, la, ln)
                match_s.append(sec)
                ids = [c['place']['contentId'] for c in j.get('candidates', [])]
                d = j.get('decision', f'HTTP_{s}')
                runs.append({'rep': rep, 'file': r['file'], 'level': r.get('level', ''), 'answer': cid, 'mode': mode,
                             'decision': d, 'top': ids[:3], 'score': [c['score'] for c in j.get('candidates', [])[:3]], 'sec': round(sec, 3)})
                if d == 'CONFIRMED' and ids:
                    _, _, ns = narrate(ids[0], j.get('matchId'))
                    narr_s.append(ns)
            print(f'\r{rep + 1}/{REPEAT}회 {rows.index(r) + 1}/{len(rows)}', end='', flush=True)
    print()

    def stats(mode, level=None):
        rs = [x for x in runs if x['mode'] == mode and x['answer'] != 'NOT_IN_DB' and (level is None or x['level'] == level)]
        conf = [x for x in rs if x['decision'] == 'CONFIRMED']
        return {'n': len(rs),
                'top1': sum(1 for x in rs if x['top'][:1] == [x['answer']]),
                'top3': sum(1 for x in rs if x['answer'] in x['top'][:3]),
                'confirmed': len(conf), 'confirmedRight': sum(1 for x in conf if x['top'][:1] == [x['answer']]),
                'decisions': {d: sum(1 for x in rs if x['decision'] == d) for d in sorted({x['decision'] for x in rs})}}

    unk = [x for x in runs if x['answer'] == 'NOT_IN_DB']
    res = {'base': BASE, 'repeat': REPEAT, 'photos': len(rows), 'at': time.strftime('%Y-%m-%dT%H:%M:%S%z'),
           'geo': stats('geo'), 'nogeo': stats('nogeo'),
           'byLevel': {lv: stats('geo', lv) for lv in sorted({r.get('level', '') for r in rows if r['content_id'] != 'NOT_IN_DB'})},
           'notInDb': {'n': len(unk), 'notFound': sum(1 for x in unk if x['decision'] in ('NOT_FOUND', 'OCR_FAIL'))},
           'matchSec': {'n': len(match_s), 'p90': p90(match_s), 'within5': sum(1 for x in match_s if x <= 5)},
           'narrationSec': {'n': len(narr_s), 'p90': p90(narr_s), 'within10': sum(1 for x in narr_s if x <= 10)},
           'runs': runs}
    json.dump(res, open(os.path.join(HERE, 'result.json'), 'w', encoding='utf-8'), ensure_ascii=False, indent=1)

    g, n = res['geo'], res['nogeo']
    print(f'사진 {len(rows)}장 × {REPEAT}회')
    print('| 항목 | 기준 | 위치 있음 | 위치 없음 |\n|---|---|---|---|')
    print(f"| Top-1 | 70% | {pct(g['top1'], g['n'])} | {pct(n['top1'], n['n'])} |")
    print(f"| Top-3 | 85% | {pct(g['top3'], g['n'])} | {pct(n['top3'], n['n'])} |")
    print(f"| 확정 정밀도 | 95% | {pct(g['confirmedRight'], g['confirmed'])} | {pct(n['confirmedRight'], n['confirmed'])} |")
    print(f"| 판정 | - | {g['decisions']} | {n['decisions']} |")
    if unk:
        print(f"| 미등록 NOT_FOUND | 80% | {pct(res['notInDb']['notFound'], len(unk))} | |")
    m, t = res['matchSec'], res['narrationSec']
    print(f"| 식별 응답 p90 | 90%가 5초 이내 | {m['p90']:.2f}초, {pct(m['within5'], m['n'])} | |")
    if t['n']:
        print(f"| 설명 응답 p90 | 90%가 10초 이내 | {t['p90']:.2f}초, {pct(t['within10'], t['n'])} | |")
    print('난이도별 Top-1(위치 있음):', {k: pct(v['top1'], v['n']) for k, v in res['byLevel'].items()})


if __name__ == '__main__':
    main()
