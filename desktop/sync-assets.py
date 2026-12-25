"""Refresh the shared Windows and Android data used by go:embed."""
import json
import pathlib
import re
import shutil

root = pathlib.Path(__file__).resolve().parent
windows = root.parent / 'windows' / 'src'
assets = root / 'assets'
assets.mkdir(exist_ok=True)
shutil.copyfile(root.parent / 'android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png', assets / 'icon.png')
shutil.copyfile(windows / 'tachyon-snapshot.zip', assets / 'tachyon-snapshot.zip')
dns = (windows / 'DnsBenchmark.cs').read_text(encoding='utf-8-sig').split('string[,] BuiltInResolvers =')[1].split('};')[0]
rows = re.findall(r'\{ "([^"]+)", "([^"]+)" \}', dns)
assert len(rows) > 40
(assets / 'dns-catalog.tsv').write_text(''.join(f'{name}\t{server}\n' for name,server in rows)+(windows / 'dns-catalog.tsv').read_text(),encoding='utf-8')
warp = (windows / 'Warp.cs').read_text(encoding='utf-8-sig')
presets = dict(re.findall(r'const string WarpGenerationPreset([13]) = "([^"]+)"',warp))
regions = dict(re.findall(r'new KeyValuePair<string, string>\("([^"]+)", "([^"]+\.llimonix\.pw)"\)',warp))
assert len(regions)==10 and len(presets)==2
(assets / 'generation.json').write_text(json.dumps({'regions':regions,'presets':{k:v.replace('\\n','\n') for k,v in presets.items()}},ensure_ascii=False,indent=2)+'\n')
