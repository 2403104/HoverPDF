#!/usr/bin/env python3
"""Builds the offline dictionaries bundled in app/src/main/assets.

usage: build_dictionaries.py EN_HI.jsonl HINDI.jsonl CSV SIMPLE.jsonl.gz WORDNET_DICT_DIR EXC_DIR OUT_DIR

Binary format (little endian), memory-mapped by Dictionary.kt:
  int32 magic 'HPD1', int32 n
  int32 keyOffsets[n+1], int32 valOffsets[n+1]   (relative to the blobs)
  key blob (UTF-8, sorted bytewise), value blob (UTF-8)
Value: one sense per line, tab separated:
  hi.bin     pos \t hindi, hindi, ... \t english hint
  en.bin     pos \t definition \t example
  lemma.bin  base forms, space separated
easy.txt     common words, one per line
"""
import collections, csv, glob, gzip, json, os, re, struct, sys, unicodedata

en_hi, hindi, csvf, simple, wn, exc, out = sys.argv[1:8]
DEV = re.compile(r'[\u0900-\u097F]')
POS = {'noun': 'noun', 'verb': 'verb', 'adj': 'adjective', 'adjective': 'adjective', 'adv': 'adverb',
       'adverb': 'adverb', 'name': 'name', 'proper noun': 'name', 'pron': 'pronoun', 'pronoun': 'pronoun',
       'prep': 'preposition', 'preposition': 'preposition', 'conj': 'conjunction', 'conjunction': 'conjunction',
       'intj': 'interjection', 'interjection': 'interjection', 'det': 'determiner', 'determiner': 'determiner',
       'num': 'number', 'phrase': 'phrase', 'prep_phrase': 'phrase', 'proverb': 'phrase', 'article': 'determiner',
       'abbrev': 'abbreviation', 'contraction': 'contraction', 'particle': 'particle', 'prefix': 'prefix',
       'suffix': 'suffix', 'symbol': 'symbol', 'character': 'letter', 'letter': 'letter'}
SKIP = {'prefix', 'suffix', 'symbol', 'letter'}


def clean(s):
    return re.sub(r'\s+', ' ', unicodedata.normalize('NFC', s or '')).strip()


def key(w):
    w = unicodedata.normalize('NFKC', w).lower().replace('\u2019', "'").replace('_', ' ')
    return re.sub(r'\s+', ' ', w).strip()


def short(s, n):
    s = clean(s)
    return s if len(s) <= n else s[:n].rsplit(' ', 1)[0].rstrip(' ,;:') + '…'


def write(name, d):
    items = sorted((k.encode(), v.encode()) for k, v in d.items() if k and v)
    ko, vo = [0], [0]
    for k, v in items:
        ko.append(ko[-1] + len(k)); vo.append(vo[-1] + len(v))
    n = len(items)
    with open(os.path.join(out, name), 'wb') as f:
        f.write(b'HPD1' + struct.pack('<i', n))
        f.write(struct.pack(f'<{n+1}i', *ko)); f.write(struct.pack(f'<{n+1}i', *vo))
        for k, _ in items: f.write(k)
        for _, v in items: f.write(v)
    print(name, n, 'entries', os.path.getsize(os.path.join(out, name)) // 1024, 'KiB')


def okhi(w):
    return bool(w) and bool(DEV.search(w)) and len(w) <= 60 and not re.search(r'[A-Za-z\[\]{}|<>]', w) \
        and not w.startswith('-') and not w.endswith('-')


# ---------- inflections (form -> base) ----------
with gzip.open(simple, 'rt', encoding='utf8') as f:
    data = [json.loads(l) for l in f]
data = [d for d in data if d.get('lang_code') == 'en' and d.get('word')]
data.sort(key=lambda d: d['word'] != d['word'].lower())
wnwords = {key(l.split()[0]) for fn in ('noun', 'verb', 'adj', 'adv')
           for l in open(os.path.join(wn, 'index.' + fn), encoding='latin1') if not l.startswith('  ')}
forms = collections.defaultdict(list)
INFL = re.compile(r"(?:The |This is the )?(?:plural|past tense|past participle|present participle|simple past|"
                  r"third[- ]person singular|comparative|superlative)[^.]*? (?:form )?of ['\"]?([A-Za-z\-]+)", re.I)
for fn in glob.glob(os.path.join(exc, '**', '*.exc'), recursive=True):
    for l in open(fn, encoding='latin1'):
        t = [key(x) for x in l.split()]
        for b in t[1:]:
            if b != t[0] and ' ' not in b and b not in forms[t[0]]: forms[t[0]].append(b)
irregular = set(forms)
nouns = {key(l.split()[0]) for l in open(os.path.join(wn, 'index.noun'), encoding='latin1') if not l.startswith('  ')}
for d in data:
    k = key(d['word'])
    if k in irregular or k not in wnwords: continue      # an inflected form's own page
    for fm in d.get('forms', []):
        w = key(fm.get('form', ''))
        if w != k and re.fullmatch(r"[a-z'\-]+", w) and w[:1] == k[:1] and k not in forms[w] and w not in forms.get(k, []):
            forms[w].append(k)

def misleading(w, b):
    """'number' is not about 'numb': nouns that only look like a regular comparative."""
    return w in nouns and w.endswith(('er', 'est')) and w[:len(b) - 1] == b[:-1]


for w in list(forms): forms[w] = [b for b in forms[w] if not misleading(w, b)]
forms = collections.defaultdict(list, {w: v for w, v in forms.items() if v})


# ---------- Hindi ----------
hi = collections.OrderedDict()          # key -> OrderedDict[(pos,hint)] -> [words]


def add(k, pos, hint, words):
    if pos in SKIP: return
    e = hi.setdefault(k, collections.OrderedDict())
    lst = e.setdefault((pos, hint), [])
    for w in words:
        w = clean(w).strip(' .,;')
        if okhi(w) and w not in lst: lst.append(w)


exact = collections.defaultdict(set)     # prefer lower-case headwords over names
rows = [json.loads(l) for l in open(en_hi, encoding='utf8')]
rows.sort(key=lambda r: r['word'] != r['word'].lower())
for r in rows:
    pos = POS.get(r['pos'], r['pos'] or '')
    for t in r['tr']:
        if t['w']: add(key(r['word']), pos, short(t['s'], 70), re.split(r'\s*[,;/]\s*', t['w']))
print('wiktionary en->hi keys', len(hi))
primary = {k for k, e in hi.items() if any(p != 'name' for p, _ in e)}


def covered(k):
    """True when a better source already answers this word, directly or through its base form."""
    return k in primary or any(b in primary for b in forms.get(k, []))



# Hindi Wiktionary entries whose gloss is a plain English word or short phrase, reversed.
rev = collections.defaultdict(lambda: collections.OrderedDict())
for l in open(hindi, encoding='utf8'):
    d = json.loads(l)
    pos = POS.get(d.get('pos'), d.get('pos') or '')
    if pos in SKIP or not okhi(d['word']): continue
    for s in d.get('senses', []):
        tags = set(s.get('tags', []))
        if tags & {'form-of', 'alt-of', 'obsolete', 'archaic', 'rare', 'dialectal', 'misspelling'}: continue
        for g in (s.get('glosses') or [])[-1:]:
            g = re.sub(r'\([^)]*\)', '', g)
            for i, p in enumerate(re.split(r'[,;]', g)):
                p = clean(p).strip(' .')
                p = re.sub(r'^(to|a|an|the) ', '', p, flags=re.I)
                if re.fullmatch(r"[A-Za-z][A-Za-z' \-]{1,40}", p) and p.count(' ') <= 3:
                    rev[key(p)].setdefault(pos, []).append((i, d['word']))
for k, by in rev.items():
    if covered(k): continue
    for pos, ws in by.items():
        have = {w for (p, _), l in hi.get(k, {}).items() for w in l}
        new = [w for _, w in sorted(ws, key=lambda x: x[0]) if w not in have][:6]
        if new: add(k, pos, '', new)
print('+ reversed', len(hi))

# Community word list: fills the gaps only.
have = set(hi)
extra = collections.OrderedDict()
with open(csvf, encoding='utf8', errors='replace', newline='') as f:
    for row in csv.reader(f):
        if len(row) < 3 or '\ufffd' in row[1]: continue
        k = key(row[0])
        if not re.fullmatch(r"[a-z][a-z' .\-]{0,40}", k) or k in have or covered(k): continue
        p = POS.get(clean(row[2]).lower(), '')
        extra.setdefault(k, collections.OrderedDict()).setdefault(p, []).extend(re.split(r'\s*[,;]\s*', clean(row[1])))
for k, by in extra.items():
    for p, ws in by.items():
        add(k, p, '', sorted(dict.fromkeys(ws), key=lambda w: len(w) > 25)[:6])
print('+ list', len(hi))

hv = {}
for k, e in hi.items():
    lines, seen = [], set()
    for (p, hint), ws in e.items():
        t = ', '.join(ws[:6])
        if ws and (p, t) not in seen:
            seen.add((p, t)); lines.append('\t'.join((p, t, hint)))
    if lines: hv[k] = '\n'.join(lines[:12])
# Articles have no real Hindi equivalent; the sources give misleading words for them.
hv['the'] = 'determiner\tवह, यह\toften not translated in Hindi'
hv['a'] = hv['an'] = 'determiner\tएक, कोई\tone; any one'
write('hi.bin', hv)

# ---------- English ----------
en = collections.OrderedDict()
low = collections.OrderedDict()
for d in data:
    pos = POS.get(d.get('pos'), d.get('pos') or '')
    if pos in SKIP: continue
    k = key(d['word'])
    for s in d.get('senses', []):
        gs = s.get('glosses')
        if not gs: continue
        if set(s.get('tags', [])) & {'form-of', 'alt-of'}: continue
        g = short(gs[-1], 260)
        if len(g) < 4 or g.endswith(':') and len(g) < 12: continue
        m = INFL.match(g)
        if m:
            b = key(m.group(1))
            if b != k and b not in forms[k] and not misleading(k, b): forms[k].append(b)
            continue
        ex = ''
        for x in s.get('examples') or []:
            if x.get('text') and len(x['text']) <= 120: ex = clean(x['text']); break
        l = low.setdefault(k, [])
        if len(l) < 8: l.append('\t'.join((pos, g, ex)))
print('simple english keys', len(low))

WP = {'n': 'noun', 'v': 'verb', 'a': 'adjective', 's': 'adjective', 'r': 'adverb'}
syn = {}
for fn in ('noun', 'verb', 'adj', 'adv'):
    for l in open(os.path.join(wn, 'data.' + fn), encoding='latin1'):
        if l.startswith('  '): continue
        head, gloss = l.split(' | ', 1)
        syn[(fn, head[:8])] = gloss.strip()
wnd = {}
for fn in ('noun', 'verb', 'adj', 'adv'):
    for l in open(os.path.join(wn, 'index.' + fn), encoding='latin1'):
        if l.startswith('  '): continue
        t = l.split()
        k = key(t[0]); npt = int(t[3]); ns = int(t[2]); tagged = int(t[4 + npt + 1])
        for off in t[6 + npt:6 + npt + min(ns, 4)]:
            g = syn[(fn, off)]
            ex = re.findall(r'"([^"]{4,110})"', g)
            df = short(re.split(r';\s*"', g)[0].strip(' ;'), 260)
            wnd.setdefault(k, []).append((tagged, '\t'.join((WP[t[1]], df, ex[0] if ex else ''))))
for k, l in wnd.items():
    if k in low: continue
    l.sort(key=lambda x: -x[0])         # stable: most used part of speech first
    en[k] = '\n'.join(x[1] for x in l[:8])
for k, l in low.items(): en[k] = '\n'.join(l)
write('en.bin', en)

def bases(v):
    v = [b for b in v if not (b.endswith('ing') and (b[:-3] in v or b[:-3] + 'e' in v))]
    return ' '.join([b for b in v if not forms.get(b)] or v)      # leaves -> leaf, leave


write('lemma.bin', {k: bases(v) for k, v in forms.items()})

# ---------- easy words ----------
# Words that Simple Wiktionary itself uses often are easy; long selections explain only the rest.
cnt = collections.Counter()
for d in data:
    for s in d.get('senses', []):
        for t in (s.get('glosses') or []) + [x.get('text') or '' for x in s.get('examples') or []]:
            cnt.update(re.findall(r"[a-z]+(?:'[a-z]+)?", t.lower().replace('\u2019', "'")))
easy = sorted(w for w, c in cnt.items() if c >= 40)
with open(os.path.join(out, 'easy.txt'), 'w') as f: f.write('\n'.join(easy))
print('easy.txt', len(easy))
