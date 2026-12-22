package android.view; import android.graphics.*; import android.content.*;
public class View { public static int invalidations; public View(Context c){} public int getWidth(){return 640;} public int getHeight(){return 480;} public void invalidate(){invalidations++;} protected void onDraw(Canvas c){} public void render(Canvas c){onDraw(c);} }
