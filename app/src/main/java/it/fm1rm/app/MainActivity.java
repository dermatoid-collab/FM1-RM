package it.fm1rm.app;
import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.webkit.*;
import androidx.webkit.WebViewAssetLoader;
import java.io.ByteArrayInputStream;
import android.widget.Toast;

public class MainActivity extends Activity {
 private WebView web;
 private ValueCallback<Uri[]> picker;
 private static final String HOME="https://appassets.androidplatform.net/assets/fm1/index.html";
 private static final String ONLINE="https://joakimeriksson.github.io/fm1-emu/";
 private String home=ONLINE;
 private void reset(boolean library){
   if(library) web.loadUrl(home); else web.reload();
 }
 private void immersive(){getWindow().getDecorView().setSystemUiVisibility(5894);}
 @Override public void onCreate(Bundle b){
  super.onCreate(b); immersive(); getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  web=new WebView(this);
  android.widget.LinearLayout root=new android.widget.LinearLayout(this); root.setOrientation(1);
  android.widget.LinearLayout bar=new android.widget.LinearLayout(this);
  String[] names={"BACK / LIBRARY","RESTART","ONLINE","OFFLINE"};
  for(int i=0;i<names.length;i++){
   final int action=i; android.widget.Button button=new android.widget.Button(this); button.setText(names[i]); button.setAllCaps(false);
   bar.addView(button,new android.widget.LinearLayout.LayoutParams(0,-2,1));
   button.setOnClickListener(v->{if(action==0)reset(true);else if(action==1)reset(false);else {home=action==2?ONLINE:HOME;reset(true);}});
  }
  root.addView(bar,new android.widget.LinearLayout.LayoutParams(-1,-2));
  root.addView(web,new android.widget.LinearLayout.LayoutParams(-1,0,1));setContentView(root);
  WebSettings s=web.getSettings(); s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true); s.setAllowFileAccess(false); s.setAllowContentAccess(true); s.setMediaPlaybackRequiresUserGesture(true); s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
  final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
    .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this)).build();
  web.setWebViewClient(new WebViewClient(){
   @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r){
    Uri u=r.getUrl();
    if ("https".equals(u.getScheme()) && "appassets.androidplatform.net".equals(u.getHost())) {
      WebResourceResponse response=loader.shouldInterceptRequest(u);
      if(response!=null) {
       if(u.getPath()!=null && u.getPath().endsWith(".wasm")) response.setMimeType("application/wasm");
       if(u.getPath()!=null && u.getPath().endsWith(".js")) response.setMimeType("text/javascript");
       return response;
      }
    }
    return null;
   }
   @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r){
    Uri u=r.getUrl();
    if("https".equals(u.getScheme()) && "appassets.androidplatform.net".equals(u.getHost()) && u.getPath()!=null && u.getPath().startsWith("/assets/fm1/")) return false;
    if("https".equals(u.getScheme()) && "joakimeriksson.github.io".equals(u.getHost()) && u.getPath()!=null && u.getPath().startsWith("/fm1-emu/")) return false;
    if(!r.isForMainFrame()) return false;
    if(r.isForMainFrame() && "https".equals(u.getScheme())) {try{startActivity(new Intent(Intent.ACTION_VIEW,u));}catch(Exception e){Toast.makeText(MainActivity.this,"Cannot open link",Toast.LENGTH_SHORT).show();}}
    return true;
   }
  });
  web.setWebChromeClient(new WebChromeClient(){
   @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p){
    if(picker!=null)picker.onReceiveValue(null); picker=cb;
    try{startActivityForResult(p.createIntent(),101);return true;}catch(Exception e){picker=null;return false;}
   }
  });
  web.setDownloadListener((url,ua,disposition,mime,length)->{if(url.startsWith("https://")){try{startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)));}catch(Exception ignored){}}else Toast.makeText(this,"Local backup export not yet supported",Toast.LENGTH_LONG).show();});
  web.loadUrl(home);
 }
 @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);if(request==101 && picker!=null){picker.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result,data));picker=null;}}
 @Override public void onWindowFocusChanged(boolean f){super.onWindowFocusChanged(f);if(f)immersive();}
 @Override protected void onPause(){super.onPause();if(web!=null)web.onPause();}
 @Override protected void onResume(){super.onResume();if(web!=null)web.onResume();}
 @Override public void onBackPressed(){reset(true);}
 @Override protected void onDestroy(){if(picker!=null)picker.onReceiveValue(null);if(web!=null)web.destroy();super.onDestroy();}
}
