from pathlib import Path
import sys, shutil
sys.path.insert(0,str(Path(__file__).parent/'packages'))
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont
from fontTools.pens.ttGlyphPen import TTGlyphPen
from fontTools.pens.transformPen import TransformPen
from fontTools.pens.recordingPen import DecomposingRecordingPen
from fontTools.ttLib.tables._g_l_y_f import Glyph
from fontTools import subset
base=Path(__file__).resolve().parent
main=base.parent.parent/'app/src/main'
out=main/'res/font'
out.mkdir(parents=True,exist_ok=True)
notices=main/'assets/fonts'
notices.mkdir(parents=True,exist_ok=True)
def make(source,weight,name,stretch,slope):
 f=TTFont(base/(source+'.ttf'),recalcTimestamp=False)
 f=instantiateVariableFont(f,{'wght':weight},inplace=True)
 family='Resonant '+name
 for key,text in {1:family,2:'Regular',3:'1.00;TEXN;'+family.replace(' ',''),4:family,5:'Version 1.00',6:family.replace(' ',''),16:family,17:'Regular'}.items():
  f['name'].removeNames(nameID=key)
  f['name'].setName(text,key,3,1,0x409)
  f['name'].setName(text,key,1,0,0)
 f['OS/2'].usWeightClass=weight
 table=f['glyf']
 if slope or stretch != 1:
  glyphs=f.getGlyphSet()
  fixed={}
  for k in f.getGlyphOrder():
   pen=TTGlyphPen(None)
   r=DecomposingRecordingPen(glyphs)
   glyphs[k].draw(r)
   t=TransformPen(pen,(stretch,0,slope,1,-29 if slope else 0,0))
   if slope and k in ['period','periodcentered','hyphen','bullet']:
    glyph=table[k]; glyph.recalcBounds(table)
    x,y=(glyph.xMin+glyph.xMax)/2,(glyph.yMin+glyph.yMax)/2
    a,b=(glyph.xMax-glyph.xMin)/2,(glyph.yMax-glyph.yMin)/2
    if k=='hyphen':
     pts=[(-1,-1),(.65,-1),(1,1),(-.65,1)]
     t.moveTo((x-a,y-b));t.lineTo((x-.65*a,y+b));t.lineTo((x+a,y+b));t.lineTo((x+.65*a,y-b))
    elif k=='bullet':
     t.moveTo((x-a,y-b));t.lineTo((x-a,y+b));t.lineTo((x+a,y))
    else:
     t.moveTo((x,y+b));t.qCurveTo((x+.28*a,y+.32*b),(x+a,y))
     t.qCurveTo((x+.31*a,y-.32*b),(x,y-b));t.qCurveTo((x-.34*a,y-.34*b),(x-a,y))
     t.qCurveTo((x-.32*a,y+.32*b),(x,y+b))
    t.closePath()
   else:r.replay(t)
   fixed[k]=pen.glyph()
  for k,g in fixed.items():
   width,lsb=f['hmtx'][k]
   table[k]=g
   g.recalcBounds(table)
   f['hmtx'][k]=round(stretch*width),getattr(g,'xMin',0)
  for tag in ['prep','fpgm','cvt ','gasp','STAT']:
   if tag in f: del f[tag]
  f['post'].italicAngle=-5.0 if slope else 0
  f['hhea'].caretSlopeRun=round(slope*1000)
  f['hhea'].caretSlopeRise=1000
 f.save(out/(name.lower()+'.ttf'))
 assert all(ord(c) in f.getBestCmap() for c in 'Моя волна АБВГДёйЖЛЮЯNEWLIGHTCHILD')
 shutil.copyfile(base/(source+'-OFL.txt'),notices/(source+'-OFL.txt'))
 print(name,(out/(name.lower()+'.ttf')).stat().st_size)
make('Unbounded',800,'Display',.835,.092)
make('Unbounded',800,'Lyrics',.835,0)
make('Onest',720,'Strong',1,0)
make('Onest',490,'Text',1,0)

