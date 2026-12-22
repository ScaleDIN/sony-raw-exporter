package com.rawexporter; import com.rawexporter.core.*; import java.io.*; import java.util.*; import java.util.concurrent.atomic.AtomicBoolean;
/** Renders the histogram and sharpness overlays for the first photos on the card, and times both checks. */
public class Overlays { public static void main(String[] a)throws Exception{ File dcim=new File(a[0],"DCIM"); Catalog c=new Catalog(dcim); List<String> shots=c.shots(); int n=Math.min(Integer.parseInt(a[2]),shots.size());
  for(int i=0;i<n;i++){ File f=c.resolve(shots.get(i)); PhotoInfo p=PhotoInfo.read(f); if(p.raw==null)continue; long t=System.nanoTime(); RawAnalysis.Histogram h=RawAnalysis.histogram(f,p.raw); long u=System.nanoTime(); RawAnalysis.Sharpness s=RawAnalysis.sharpness(f,p.raw,new AtomicBoolean()); long v=System.nanoTime(); int sharp=0; for(float x:s.values)if(x>0.3f)sharp++;
   System.out.printf("%s packed=%b histogram %d ms, sharpness %d ms, sharp cells %.2f%%, best %d,%d, clipped %.2f %.2f %.2f%n",shots.get(i),p.raw.packed,(u-t)/1000000,(v-u)/1000000,100f*sharp/s.values.length,s.bestX,s.bestY,h.clipped[0],h.clipped[1],h.clipped[2]); }
  if(a[1].equals("-"))return; Harness.out=a[1]; PickerView p=new PickerView(null,c,new LinkedHashMap<String,Long>()); Harness.shot(p,"o_grid"); p.open();
  for(int i=0;i<n;i++){ Harness.shot(p,"o"+i+"_plain"); p.nextOverlay(); Harness.shot(p,"o"+i+"_hist"); p.nextOverlay(); Harness.shot(p,"o"+i+"_sharp"); p.open(); Harness.shot(p,"o"+i+"_best"); p.open(); p.nextOverlay(); p.move(1,0); }
  p.release(); System.exit(0); } }
