"""Assemble pinned local metadata, never download music. Input files stored in tools/index."""
import json, csv, re
from urllib.parse import urlparse
from pathlib import Path
here = Path(__file__).resolve().parent
directory = here / 'index'
assets = here.parent/'app/src/main/assets'
def load(name): return json.loads((directory/name).read_text(encoding='utf8'))
def rows(p): return csv.reader((directory/p).read_text(encoding='utf8').splitlines(),delimiter='\t',quoting=csv.QUOTE_NONE)
def save(path, value): (assets/path).write_text(json.dumps(value,ensure_ascii=False,separators=(',',':')),encoding='utf8')
index = load('list_v2.json')
base = index['sources'][0]
tune = load('tune-index.json')
added = tune['sources'][0]
hashes = {i:(h,n,c) for i,h,n,c in rows('blobs.tsv')}
names,manifest,audio = {},{},{}
def record(i,url,h,n,ms,data):
    assert i.isdecimal() and 0<int(n)<120*1024**2 and re.fullmatch('[a-f0-9]{40}|[a-f0-9]{64}',h)
    u=urlparse(url)
    assert u.scheme=='https' and u.netloc in ('raw.githubusercontent.com','github.com')
    assert '\t' not in url and not u.query and not u.fragment and '..' not in u.path
    assert url not in manifest and i not in data
    if u.netloc=='raw.githubusercontent.com':
        m = re.fullmatch(r'/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/[0-9a-f]{40}/tracks/([0-9]+)(?:\.(?:flac|mp3))?',u.path)
        assert (m and (m[1]==i or
                    (u.path.startswith('/malinnary/FkCData/') and len(m[1])==15 and m[1][:2] in ('82','83') and i=='9'+m[1][1:]) or
                    (u.path.startswith('/Sup4ik-cmd/ymc-replacements/') and len(m[1])==9 and i=='990'+m[1]))) or (
                    u.path=='/thetunix/FkCensorDataYMM/ad0ee6770028cc765245509e8c7adffdcc544a46/tracks/u'+i and len(i) in (15,16))
    assert i not in ('132069094','810000000000001','146081953','118841478') and not re.fullmatch(r'8[23][0-9]{13}',i)
    manifest[url]=(i,h,n)
    entry=dict(url=url,rev=h)
    if int(ms)>0: entry.update(durationMs=int(ms))
    data[i]=entry
for i,shard,ms,artist,title in rows('catalog.tsv'):
    h,n,commit=hashes[i]
    url=f'https://raw.githubusercontent.com/fcensor-data/FkCensorData_{shard}/{commit}/tracks/{i}'
    record(i,url,h,n,ms,audio)
    names[i]=(ms,artist,title)
tune_urls={}
tune_assets={a['name'][:-4]:a for a in load('release.json')}
for i,track in added['tracks'].items():
    a=tune_assets[i]
    assert a['url']==f'https://github.com/tune-music/tune-catalog-data/releases/download/audio-1/{i}.mp3'
    record(i,a['url'],a['hash'],a['size'],track.get('durationMs',0),tune_urls)
extra=0
for path in ('extra.tsv','expansion.tsv'):
    for i,source,ms,artist,title,url,h,n in rows(path):
        assert i not in names and i not in tune_urls and url.startswith('https://raw.githubusercontent.com/'+source+'/')
        assert artist.strip() and title.strip()
        record(i,url,h,n,ms,audio)
        names[i]=(ms,artist,title)
        extra+=1
for i,cover,*people in rows('credits.tsv'):
    assert i in names and len(names[i])==3
    assert not cover or re.fullmatch(r'https://(?:avatars\.yandex\.net|music-avatars\.music\.yandex\.net)/get-music-content/[0-9]+/[A-Za-z0-9_.-]+/%%',cover)
    assert people and len(people)%2==0 and ', '.join(people[1::2])==names[i][1]
    assert all(a.isdecimal() and 0<int(a)<=90000000 for a in people[::2])
    assert len(set(people[::2]))==len(people)//2
    names[i]=(*names[i],cover,*people)
releases=load('releases.json')
for i,t in releases['tracks'].items():
    assert i not in base['tracks'] and i in audio and int(i)>9000000000
    assert t['title']==names[i][2] and ', '.join(a['name'] for a in t['artists'])==names[i][1]
    assert all((i=='600000001000999' and a==dict(name='5 Плюх',id='')) or 0<int(a['id'])<=90000000 for a in t['artists'])
    if 'coverUri' in t:
        assert re.fullmatch(r'https://raw\.githubusercontent\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/[0-9a-f]{40}/covers/u?[0-9]+\.(?:png|jpe?g)',t['coverUri'])
    assert t['durationMs']==audio[i]['durationMs']
    base['tracks'][i]=t
for i,a in releases['albums'].items():
    assert i not in base['albums'] and i not in added['albums'] and 900000000<int(i)<9000000000
    assert a['volumes'] and all(vol and all(k in audio for k in vol) for vol in a['volumes'])
    assert (i=='2400000001' and a['coverUri']=='https://avatars.yandex.net/get-music-content/16508792/ebb977d3.p.755171/%%') or re.fullmatch(r'https://raw\.githubusercontent\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/[0-9a-f]{40}/(?:covers|images)/[A-Za-z0-9_-]+\.jpe?g',a['coverUri'])
    base['albums'][i]=a
# The first five IDs of this EP are already in the base. Add the last track in place.
ep=base['albums']['2000000009']['volumes'][0]
assert [e['id'] for e in ep]==[str(600000001000086+n) for n in range(5)]
assert base['tracks']['600000827773560']['title']=='Суицид'
ep.append({'id':'600000827773560'})
base['tracksStorages']=[{'tracks':audio}]
added['tracksStorages']=[{'tracks':tune_urls}]
save('fc.json',index)
save('tune.json',tune)
(assets/'catalog.tsv').write_text(''.join('\t'.join((i,*v))+'\n' for i,v in names.items()),encoding='utf8',newline='\n')
(assets/'pins.tsv').write_text(''.join('\t'.join(map(str,(url,*v)))+'\n' for url,v in manifest.items()),encoding='utf8',newline='\n')
print('Unique audio IDs:',len(set(audio)|set(tune_urls)),'Fck:',len(audio),'Tune:',len(tune_urls),'Extra:',extra)

