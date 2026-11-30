import difflib
import hashlib
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile

baseline,candidate,source_jar,evidence=map(Path,sys.argv[1:])
archive_hash=hashlib.sha256(source_jar.read_bytes()).hexdigest()
assert archive_hash=='ccb9a570f102b776974dd3ab5a5dd96972c90e2dd30cd3e9ecc59d854f1dc1b0'
shutil.copytree(baseline,candidate)
path='org/apache/fontbox/ttf/'
work=evidence.parent/'fontbox-glyf-src'
classes=work/'classes'
classes.mkdir(parents=True)
patch=[]
with zipfile.ZipFile(source_jar) as archive:
    for name in ('GlyphTable','RandomAccessReadDataStream'):
        relative=path+name+'.java'
        original=archive.read(relative).decode()
        if name=='GlyphTable':
            changed=original.replace('import org.apache.pdfbox.io.RandomAccessReadBuffer;\n\n','')
            before='''        try (RandomAccessReadBuffer read = new RandomAccessReadBuffer(dataBytes))
        {
            this.data = new RandomAccessReadDataStream(read);
        }'''
            assert changed.count(before)==1
            changed=changed.replace(before,'        this.data = new RandomAccessReadDataStream(dataBytes);')
        else:
            anchor='''    RandomAccessReadDataStream(InputStream inputStream) throws IOException'''
            at=original.index(anchor)
            before=original.rindex('    /**',0,at)
            changed=original[:before]+'''    /**
     * Takes ownership of the freshly allocated data for a single glyph table.
     */
    RandomAccessReadDataStream(byte[] ownedData) throws IOException
    {
        length = ownedData.length;
        if (length > Integer.MAX_VALUE - 8)
        {
            throw new IOException("Stream is too long, size: " + length);
        }
        data = ownedData;
    }

'''+original[before:]
        patch.extend(difflib.unified_diff(original.splitlines(True),changed.splitlines(True),
            fromfile='upstream-3.0.8/'+relative,tofile='diagnostic/'+relative))
        local=work/(name+'.java')
        local.write_text(changed)
(evidence/'fontbox-glyf.patch').write_text(''.join(patch))
sources=[str(work/(name+'.java')) for name in ('GlyphTable','RandomAccessReadDataStream')]
subprocess.run(['javac','--release','8','-cp',str(baseline/'lib/*'),'-d',str(classes),*sources],check=True)
fontbox='fontbox-3.0.8.jar'
probe=candidate/'lib'/fontbox
subprocess.run(['jar','--update','--file',str(probe),'-C',str(classes),'org'],check=True)
with zipfile.ZipFile(baseline/'lib'/fontbox) as old, zipfile.ZipFile(probe) as new:
    old_crc={item.filename:item.CRC for item in old.infolist()}
    new_crc={item.filename:item.CRC for item in new.infolist()}
    assert set(old_crc)==set(new_crc)
    assert {name for name in old_crc if old_crc[name]!=new_crc[name]} == {
        path+'GlyphTable.class',path+'RandomAccessReadDataStream.class'}
for file in (baseline/'lib'/fontbox,probe):
    with (evidence/'fontbox-jars-sha256.txt').open('a') as out:
        out.write(hashlib.sha256(file.read_bytes()).hexdigest()+' '+str(file)+'\n')
