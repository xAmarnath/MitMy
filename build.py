"""Reproducible SDK-only Android build with a Go networking engine."""
import os,pathlib,subprocess,zipfile,shutil,hashlib,sys
R=pathlib.Path(__file__).resolve().parent
SDK=pathlib.Path.home()/'scoop/apps/android-clt/current'
BT=SDK/'build-tools/37.0.0'; ANDROID=SDK/'platforms/android-37.0/android.jar'
JDK=pathlib.Path.home()/'scoop/apps/openjdk21/current/bin'
OUT=R/'build';OUT.mkdir(exist_ok=True)
os.environ['PATH']=str(JDK)+os.pathsep+os.environ['PATH']
def run(*args,env=None,cwd=R):
 print('>', ' '.join(map(str,args)),flush=True)
 subprocess.run([str(x) for x in args],check=True,cwd=cwd,env=env)
for abi,arch,compiler in [('arm64-v8a','arm64','aarch64-linux-android28-clang.cmd'),('x86_64','amd64','x86_64-linux-android28-clang.cmd')]:
 folder=OUT/'native'/abi;folder.mkdir(parents=True,exist_ok=True)
 if '--skip-native' not in sys.argv:
  env=os.environ.copy();env.update(GOOS='android',GOARCH=arch,CGO_ENABLED='1',CC=str(SDK/'ndk/28.2.13676358/toolchains/llvm/prebuilt/windows-x86_64/bin'/compiler))
  run('C:/Program Files/Go/bin/go.exe','build','-buildvcs=false','-trimpath','-buildmode=pie','-ldflags=-s -w','-o',folder/'libcapture.so','.',env=env,cwd=R/'engine')
run(BT/'aapt2.exe','compile','--dir',R/'app/src/main/res','-o',OUT/'resources.zip')
manifest=R/'app/src/main/AndroidManifest.xml'
if '--debug' in sys.argv:
 manifest=OUT/'debug-manifest.xml';manifest.write_text((R/'app/src/main/AndroidManifest.xml').read_text().replace('<application ','<application android:debuggable="true" '))
run(BT/'aapt2.exe','link','-o',OUT/'base.apk','--manifest',manifest,'-I',ANDROID,'-A',R/'app/src/main/assets',OUT/'resources.zip')
work=OUT/'work'
if work.exists():
 assert work.resolve().parent==OUT.resolve() and not work.is_symlink()
 shutil.rmtree(work)
classes=work/'classes';dex=work/'dex';classes.mkdir(parents=True);dex.mkdir()
sources=work/'sources.txt';sources.write_text('\n'.join('"'+p.as_posix()+'"' for p in (R/'app/src/main/java').rglob('*.java')))
xposed=R/'compile-only/xposed-api-82.jar'
run(JDK/'javac.exe','-encoding','UTF-8','-source','11','-target','11','-classpath',str(ANDROID)+os.pathsep+str(xposed),'-d',classes,'@'+str(sources))
jar=work/'classes.jar'
with zipfile.ZipFile(jar,'w') as z:
 for p in classes.rglob('*.class'):z.write(p,p.relative_to(classes).as_posix())
run(BT/'d8.bat','--lib',ANDROID,'--classpath',xposed,'--min-api','28','--output',dex,jar)
with zipfile.ZipFile(OUT/'base.apk') as b,zipfile.ZipFile(OUT/'packed.apk','w',zipfile.ZIP_DEFLATED) as z:
 for n in b.namelist():z.writestr(n,b.read(n),compress_type=zipfile.ZIP_STORED if n in ('AndroidManifest.xml','resources.arsc') else zipfile.ZIP_DEFLATED)
 for p in dex.glob('*.dex'):z.write(p,p.name)
 for p in (OUT/'native').glob('*/libcapture.so'):z.write(p,'lib/'+p.parent.name+'/'+p.name)
run(BT/'zipalign.exe','-f','4',OUT/'packed.apk',OUT/'aligned.apk')
key=R/'local-signing.p12'
if not key.exists():run(JDK/'keytool.exe','-genkeypair','-keystore',key,'-storepass','android','-keypass','android','-alias','capture','-dname','CN=MITMy','-keyalg','RSA','-keysize','3072','-validity','3650')
apk=OUT/('MitMy-debug.apk' if '--debug' in sys.argv else 'MitMy.apk')
run(BT/'apksigner.bat','sign','--ks',key,'--ks-key-alias','capture','--ks-pass','pass:android','--key-pass','pass:android','--out',apk,OUT/'aligned.apk')
run(BT/'apksigner.bat','verify','--verbose',apk);run(BT/'zipalign.exe','-c','4',apk)
(OUT/(apk.name+'.sha256')).write_text(hashlib.sha256(apk.read_bytes()).hexdigest()+'  '+apk.name+'\n')
print('BUILT',apk,apk.stat().st_size,flush=True)
