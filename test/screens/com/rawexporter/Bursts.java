package com.rawexporter; import com.rawexporter.core.*; import java.io.*; import java.util.*;
/** Goes through the burst view. The newest folder on the card must hold just one burst, older ones single photos. */
public class Bursts { static int failed; static void check(String what,boolean ok){System.out.println((ok?"ok    ":"FAIL  ")+what);if(!ok)failed++;}
 public static void main(String[] a)throws Exception{ Harness.out=a[1]; Catalog c=new Catalog(new File(a[0],"DCIM")); int all=c.shots().size(); Map<String,Long> k=new LinkedHashMap<>(); int[] told={0}; PickerView p=new PickerView(null,c,k); p.onPicked=()->told[0]++;
  Harness.shot(p,"b1_grid"); p.move(2,0); p.openBurst(true); Harness.shot(p,"b2_ranked"); check("in burst",p.isBurst()&&p.isGrid()); check("best picked and server told",k.size()==1&&told[0]==1); String best=k.keySet().iterator().next(); System.out.println("best "+best);
  p.open(); Harness.shot(p,"b3_best"); p.open(); Harness.shot(p,"b4_best100"); p.move(1,0); Harness.shot(p,"b5_second100"); p.showGrid(); check("still in burst",p.isBurst()); p.toggle(); p.leaveBurst(); Harness.shot(p,"b6_back"); check("left burst, two picked",!p.isBurst()&&k.size()==2);
  p.openBurst(true); Harness.shot(p,"b7_again"); check("own picks kept",k.size()==2&&told[0]==1); p.zoomOut(); check("zoom lever leaves",!p.isBurst());
  for(int i=0;i<all;i++)p.move(1,0); p.openBurst(true); Harness.shot(p,"b8_single"); check("single photo just opens",!p.isBurst()&&!p.isGrid()); p.nextOverlay();Harness.shot(p,"b9");p.nextOverlay();Harness.shot(p,"b9");p.nextOverlay();Harness.shot(p,"b9_plain"); check("Up does nothing special there",!p.isBurst()&&!p.isGrid());
  p.showGrid(); for(int i=0;i<all;i++)p.move(-1,0); p.open(); for(int i=0;i<3;i++){p.nextOverlay();Harness.shot(p,"b9_up"+i);} check("Up three times opens the burst",p.isBurst()&&p.isGrid()); p.leaveBurst();
  p.openBurst(true); p.move(1,0); Harness.shot(p,"ba_moved"); check("moving away stops the search",!p.isBurst()&&p.isGrid());
  p.openBurst(true); p.release(); System.out.println(failed==0?"all passed":failed+" failed"); System.exit(failed); } }
