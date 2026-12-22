package android.graphics; import java.awt.image.BufferedImage; import java.io.*; import javax.imageio.ImageIO;
public class BitmapFactory { public static class Options { public boolean inJustDecodeBounds; public int outHeight,outWidth,inSampleSize=1; public Bitmap.Config inPreferredConfig; }
 static Bitmap d(BufferedImage b,Options o){ if(b==null)return null; o.outWidth=b.getWidth();o.outHeight=b.getHeight(); if(o.inJustDecodeBounds)return null; int s=Math.max(1,o.inSampleSize); BufferedImage r=new BufferedImage(b.getWidth()/s,b.getHeight()/s,1); r.createGraphics().drawImage(b,0,0,r.getWidth(),r.getHeight(),null); Bitmap m=new Bitmap(); m.i=r; return m; }
 public static Bitmap decodeByteArray(byte[] a,int f,int l,Options o){ try{return d(ImageIO.read(new ByteArrayInputStream(a,f,l)),o);}catch(IOException e){return null;} }
 public static Bitmap decodeFile(String p,Options o){ try{return d(ImageIO.read(new File(p)),o);}catch(IOException e){return null;} } }
