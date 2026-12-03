"""생산자 구형 일본 Parquet과 고정 읽기 계획 사이의 알려진 직렬화 차이만 허용한다."""
import hashlib
import json
from pathlib import Path
import shutil
import sys

import duckdb


def sha(path):
    with path.open('rb') as file:
        return hashlib.file_digest(file,'sha256').hexdigest()


def compatible(approved, proposed, output):
    applied = json.loads((approved/'manifest.json').read_bytes())
    plan = json.loads((proposed/'manifest.json').read_bytes())
    if (applied['mode'],plan['mode'],plan['country']) != ('isolated','report','JP'):
        raise ValueError('일본 읽기 전용 대조 자료 필요')
    for key in ('country','target','policy_sha256','input_catalog_sha256','selected','selection','user_refs'):
        if applied[key] != plan[key]:
            raise ValueError(f'계획 및 재편성 불일치 {key}')
    current = approved/'jp.parquet'
    planned = proposed/'jp.parquet'
    for root,manifest,file in [(approved,applied,current),(proposed,plan,planned)]:
        if sha(file)!=manifest['catalog']['sha256'] or sha(root/'selection.csv')!=manifest['selection']['sha256']:
            raise ValueError('산출물 해시 불일치')
    with duckdb.connect(config={'threads':1,'memory_limit':'3GB'}) as db:
        for view,path in [('a',planned),('b',current)]:
            db.read_parquet(str(path)).create_view(view)
        da, db_schema = [dict((r[0], r[1]) for r in db.execute(f'describe {name}').fetchall()) for name in ('a','b')]
        if da.keys()-db_schema.keys() != {'conflicting_source_refs'} or db_schema.keys()-da.keys() != {'db_selected'}:
            raise ValueError('알려지지 않은 스키마 차이')
        common = da.keys() & db_schema.keys()
        if any(da[key]!=db_schema[key] for key in common):
            raise ValueError('Parquet 유형 차이')
        for v in ('a','b'):
            n, keys = db.execute(f'SELECT count(*),count(distinct source_ref) FROM {v}').fetchone()
            if n!=keys or n!=applied['catalog']['rows']:
                raise ValueError('원천 키 중복 또는 행 누락')
        ignore = {'place_updated_at','enriched_at','outcome'}
        def quote(s):
            return '"'+s.replace('"','""')+'"'
        different = [f'a.{quote(c)} IS DISTINCT FROM b.{quote(c)}' for c in sorted(common-ignore)]
        for c in ('place_updated_at','enriched_at'):
            different += [f'''(a.{c} IS NOT NULL AND TRY_CAST(a.{c} AS TIMESTAMPTZ) IS NULL)
                            OR (b.{c} IS NOT NULL AND TRY_CAST(b.{c} AS TIMESTAMPTZ) IS NULL)
                            OR TRY_CAST(a.{c} AS TIMESTAMPTZ) IS DISTINCT FROM TRY_CAST(b.{c} AS TIMESTAMPTZ)''']
        different += ["""NOT (a.outcome IS NOT DISTINCT FROM b.outcome OR
                            (a.archive_place_id IS NOT NULL AND a.outcome IS NULL AND b.outcome IS NOT DISTINCT FROM 'retained_db'))""",
                      """coalesce(len(a.conflicting_source_refs),0) <> 0""",
                      """CASE WHEN b.archive_place_id IS NULL THEN b.db_selected IS NOT NULL
                              ELSE b.db_selected IS DISTINCT FROM b.in_postgres_core END""",
                      'a.source_ref IS NULL OR b.source_ref IS NULL']
        if db.execute('SELECT EXISTS (SELECT 1 FROM a FULL JOIN b USING(source_ref) WHERE '+' OR '.join(different)+')').fetchone()[0]:
            raise ValueError('카탈로그의 장소, 보강 또는 선정 정보 차이')
    output.mkdir()
    shutil.copyfile(current,output/'jp.parquet')
    shutil.copyfile(proposed/'selection.csv',output/'selection.csv')
    receipt = {'isolated_catalog_sha256':applied['catalog']['sha256'],'read_only_catalog_sha256':plan['catalog']['sha256'],
               'selection_sha256':plan['selection']['sha256'],'rows':applied['catalog']['rows'],
               'verified':'common_columns, timestamps, retained_db, db_selected, no_conflicting_source_refs'}
    plan['catalog']=applied['catalog']
    plan['compatibility_receipt']=receipt
    (output/'manifest.json').write_text(json.dumps(plan,indent=2)+'\n')
    return receipt


if __name__=='__main__':
    print(json.dumps(compatible(*map(Path,sys.argv[1:]))))
