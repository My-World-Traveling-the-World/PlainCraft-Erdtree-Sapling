from __future__ import annotations
import hashlib, json, zipfile
from pathlib import Path

project=Path(r"D:\minecraft\修补mod\1.6-RC1 源工程\golden-erdtree-sapling")
source=project/'build/libs/plaincraft-golden-erdtree-sapling-1.2.0.jar'
copies=[
 source,
 Path(r"D:\minecraft\Plain Craft Launcher 2\.minecraft\versions\1.6-RC1\mods\[黄金树苗]plaincraft-golden-erdtree-sapling-1.2.0.jar"),
 Path(r"D:\minecraft\修补mod\1.6-RC1 构建产物\黄金树创造树苗\[黄金树苗]plaincraft-golden-erdtree-sapling-1.2.0.jar"),
 Path(r"D:\minecraft\修补mod\不包含前置-CAIMEO自己写的mod\黄金树创造树苗\[黄金树苗]plaincraft-golden-erdtree-sapling-1.2.0.jar"),
 Path(r"D:\minecraft\修补mod\包含所有前置-CAIMEO自己写的mod\黄金树创造树苗\[黄金树苗]plaincraft-golden-erdtree-sapling-1.2.0.jar"),
]
def digest(path):
 h=hashlib.sha256()
 with path.open('rb') as f:
  while chunk:=f.read(8*1024*1024): h.update(chunk)
 return h.hexdigest()
expected=digest(source)
for path in copies:
 if not path.is_file() or digest(path)!=expected: raise RuntimeError(f'JAR mismatch: {path}')
with zipfile.ZipFile(source) as archive:
 mod=json.loads(archive.read('fabric.mod.json'))
 manager=archive.read('local/plaincraft/erdtreesapling/ErdtreeGenerationManager.class')
if mod['version']!='1.2.0': raise RuntimeError(mod['version'])
custom=Path(r"D:\minecraft\Plain Craft Launcher 2\.minecraft\versions\1.6-RC1\config\tanshugetrees\custom_packs")
packs=[]
for path in custom.glob('*Golden-Erdtree*.zip'):
 with zipfile.ZipFile(path) as archive:
  if 'erdtree_chunked_v1.idx' in archive.namelist(): packs.append(path.name)
if len(packs)!=1: raise RuntimeError(f'Expected exactly one installed indexed Golden Erdtree pack, got {packs}')
manifest={
 'mod_id':'plaincraft_erdtree_sapling','version':'1.2.0','minecraft':'1.21.1','loader':'Fabric',
 'dynamic_single_pack_selection':True,'multiple_pack_guard':True,'index_height_detection':True,
 'resume_bound_to_cached_index':True,'maximum_blocks_per_tick':25000,'maximum_regions_per_tick':1,
 'sha256':expected,'jar_bytes':source.stat().st_size,'verified_jar_copies':len(copies),
 'currently_selected_pack':packs[0],
 'installed_path':str(copies[1]),'archives':[str(path) for path in copies[2:]],
}
(project/'plaincraft-golden-erdtree-sapling-manifest.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
print(json.dumps(manifest,ensure_ascii=False,indent=2))