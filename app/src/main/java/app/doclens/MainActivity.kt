package app.doclens
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.text.*
import android.widget.*
import android.view.WindowInsets
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.provider.OpenableColumns
import android.content.Intent
import org.json.JSONArray
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.zip.ZipInputStream
import org.xmlpull.v1.XmlPullParser
import android.util.Xml

class MainActivity : ComponentActivity() {
 private val app get() = application as ReaderApp
 private val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
 private val sendLock = Mutex()
 private var text = ""
 private var currentUri: Uri? = null
 private var documentName = "No document selected"
 private var mode = 0
 private var figures = listOf<java.io.File>()
 private var figureIndex = 0
 private var figureZoom = 1f
 private var figureJob: Job? = null
 private var figureGeneration = 0
 private var figureFrame: Bitmap? = null
 private lateinit var documentTitle: TextView
 private lateinit var library: LinearLayout
 private lateinit var saved: LinearLayout
 private lateinit var bar: ProgressBar
 private lateinit var reader: LinearLayout
 private lateinit var speed: SeekBar
 private val prefs by lazy { getSharedPreferences("doclens", MODE_PRIVATE) }
 private val mint = Color.rgb(138,219,182)
 private val panel = Color.rgb(32,34,37)
 private val muted = Color.rgb(170,175,180)
 private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()
 private fun bg(c:Int,r:Int=16)=GradientDrawable().apply { setColor(c); cornerRadius=dp(r).toFloat() }
 private var pages = listOf<String>()
 private var index = 0
 private var font = 32f
 private var timer: Job? = null
 private var load: Job? = null
 private lateinit var status: TextView
 private lateinit var preview: ImageView
 private lateinit var progress: TextView
 private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if(uri != null) { try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch(_:Exception){}; open(uri) } }
 private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if(it) app.glasses.connect(this) else status.text="Nearby devices permission required" }
 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState)
  window.statusBarColor=Color.rgb(16,17,19); window.navigationBarColor=Color.rgb(16,17,19)
  val outer=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(Color.rgb(16,17,19)) }
  val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(20),dp(16),dp(20),dp(16)) }
  val scroll=ScrollView(this).apply { addView(root); isFillViewport=true }
  outer.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
  outer.setOnApplyWindowInsetsListener { v,i -> val b=i.getInsets(WindowInsets.Type.systemBars()); v.setPadding(b.left,b.top,b.right,b.bottom); i }
  setContentView(outer)
  fun section(t:String)=label(root,t,12f,muted).apply { setPadding(0,dp(22),0,dp(10)); letterSpacing=.10f }
  label(root,"DocLens",32f,Color.WHITE).apply { typeface=Typeface.DEFAULT_BOLD }
  val connection=card(root)
  label(connection,"Ray-Ban Display",18f,Color.WHITE)
  status=label(connection,"Ready to connect",14f,muted)
  action(connection,"Connect / disconnect",false) { if(app.glasses.status.value.ready || app.glasses.status.value.waiting) app.glasses.close("Disconnected") else if(checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED) app.glasses.connect(this) else permission.launch(Manifest.permission.BLUETOOTH_CONNECT) }
  section("CONTINUE READING")
  val resume=card(root)
  documentTitle=label(resume,prefs.getString("lastName","No document selected") ?: "No document selected",18f,Color.WHITE)
  progress=label(resume,"Open a document to begin",13f,muted)
  bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply { max=1000; progressTintList=android.content.res.ColorStateList.valueOf(mint) }
  resume.addView(bar,LinearLayout.LayoutParams(-1,dp(8)))
  action(resume,"Resume reading",true) { if(mode==3 && figures.isNotEmpty()){showFigure()} else if(pages.isNotEmpty()) { reader.visibility=android.view.View.VISIBLE; showPage() } else prefs.getString("lastUri",null)?.let { open(Uri.parse(it)) } ?: pick() }
  section("READING MODES")
  val modes=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }; root.addView(modes)
  for(pair in listOf(listOf("Reader","Speed read"),listOf("Teleprompter","Figures"))) {
   val row=LinearLayout(this); modes.addView(row)
   for(name in pair) { val tile=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; background=bg(panel); setPadding(dp(12),dp(14),dp(12),dp(14)) }
    row.addView(tile,LinearLayout.LayoutParams(0,dp(88),1f).apply { setMargins(dp(3),dp(3),dp(3),dp(3)) })
    label(tile,when(name){"Reader"->"≡";"Speed read"->"»";"Teleprompter"->"▤";else->"▧"},22f,mint)
    label(tile,name,15f,Color.WHITE)
    tile.setOnClickListener { if(name=="Figures") { enterFigures() } else { figureJob?.cancel();figureGeneration++; mode=when(name){"Speed read"->1;"Teleprompter"->2;else->0}; timer?.cancel();timer=null; if(text.isNotBlank()){index=0;paginate();reader.visibility=android.view.View.VISIBLE;showPage();if(mode!=0) toggleTimer()} else pick() } }
   }
  }
  reader=card(root); reader.visibility=android.view.View.GONE
  label(reader,"Reading preview",17f,Color.WHITE)
  preview=ImageView(this).apply { adjustViewBounds=true; setBackgroundColor(Color.BLACK); reader.addView(this,LinearLayout.LayoutParams(-1,dp(260))) }
  val nav=LinearLayout(this);reader.addView(nav)
  action(nav,"Previous",false){move(-1)};action(nav,"Next",false){move(1)}
  val fonts=LinearLayout(this);reader.addView(fonts)
  action(fonts,"A−",false){resize(-4f)};action(fonts,"A+",false){resize(4f)}
  action(reader,"Save bookmark",false){ currentUri?.let { prefs.edit().putString("bookmarkUri",it.toString()).putString("bookmarkName",documentName).putInt("bookmarkIndex",index).putInt("bookmarkMode",mode).apply(); refreshLibrary();Toast.makeText(this,"Bookmark saved",Toast.LENGTH_SHORT).show() } }
  label(reader,"Auto advance speed",13f,muted)
  speed=SeekBar(this).apply { max=25; progress=7; reader.addView(this) }
  action(reader,"Start / stop auto advance",true){toggleTimer()}
  section("YOUR DOCUMENTS")
  action(root,"+  Open document",true){pick()}
  library=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL };root.addView(library)
  section("SAVED")
  saved=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL };root.addView(saved)
  refreshLibrary()
  val bottom=LinearLayout(this).apply { setPadding(dp(8),dp(6),dp(8),dp(8));setBackgroundColor(panel) };outer.addView(bottom)
  action(bottom,"Home",false){scroll.smoothScrollTo(0,0)}
  action(bottom,"Library",false){scroll.smoothScrollTo(0,library.top)}
  action(bottom,"Saved",false){scroll.smoothScrollTo(0,saved.top)}
  action(bottom,"Settings",false){android.app.AlertDialog.Builder(this).setTitle("Reading settings").setItems(arrayOf("Smaller text","Larger text","Open reading controls")){_,i->when(i){0->resize(-4f);1->resize(4f);else->{reader.visibility=android.view.View.VISIBLE;scroll.post{scroll.smoothScrollTo(0,reader.top)}}}}.show()}
  app.advance={move(1)}
  scope.launch { app.glasses.status.collect { status.text=it.message;status.setTextColor(if(it.ready)mint else muted); if(it.ready) { if(mode==3 && figures.isNotEmpty()) showFigure() else if(pages.isEmpty()) showWelcome() else showPage() } } }
 }
 private fun label(parent:LinearLayout,s:String,size:Float,c:Int)=TextView(this).apply { text=s;textSize=size;setTextColor(c);setPadding(0,dp(3),0,dp(3));parent.addView(this) }
 private fun card(parent:LinearLayout)=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;background=bg(panel);setPadding(dp(16),dp(14),dp(16),dp(14));parent.addView(this,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(10)}) }
 private fun action(parent:LinearLayout,s:String,primary:Boolean,run:()->Unit)=TextView(this).apply { text=s;textSize=14f;gravity=Gravity.CENTER;setTextColor(if(primary)Color.rgb(16,17,19) else mint);background=bg(if(primary)mint else Color.rgb(43,46,49),10);setPadding(dp(8),dp(12),dp(8),dp(12));parent.addView(this,LinearLayout.LayoutParams(if(parent.orientation==LinearLayout.HORIZONTAL)0 else -1,-2,if(parent.orientation==LinearLayout.HORIZONTAL)1f else 0f).apply{setMargins(dp(2),dp(6),dp(2),dp(2))});setOnClickListener{run()} }
 private fun pick(){picker.launch(arrayOf("application/pdf","application/vnd.openxmlformats-officedocument.wordprocessingml.document","text/plain"))}
 private fun refreshLibrary(){
  library.removeAllViews();saved.removeAllViews()
  val a=JSONArray(prefs.getString("recent","[]") ?: "[]")
  for(i in 0 until a.length()){val u=a.getString(i);action(library,prefs.getString("name:"+u,"Document") ?: "Document",false){open(Uri.parse(u))}}
  prefs.getString("bookmarkUri",null)?.let{u->action(saved,prefs.getString("bookmarkName","Bookmark") ?: "Bookmark",false){mode=prefs.getInt("bookmarkMode",0);open(Uri.parse(u),prefs.getInt("bookmarkIndex",0))}}
  if(saved.childCount==0)label(saved,"No bookmarks yet",14f,muted)
 }
 private fun toggleTimer(){if(mode==3)return;if(timer!=null){timer?.cancel();timer=null;return};timer=scope.launch{while(isActive && index<pages.lastIndex){delay(if(mode==1) (60000L/(120+speed.progress*20)) else (speed.progress+3)*1000L);move(1)};timer=null}}
 private fun open(uri:Uri, bookmark:Int?=null) {
  timer?.cancel();timer=null;load?.cancel();figureJob?.cancel();figureGeneration++;if(mode==3)mode=0;figures=emptyList()
  load=scope.launch {
   progress.text="Reading document…"
   try {
    val result=withContext(Dispatchers.IO) {
     val mime=contentResolver.getType(uri)
     if(mime=="text/plain") contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() } else if(mime=="application/pdf" || uri.toString().endsWith(".pdf",true)) readPdf(uri) else readWord(uri)
    }
    require(result.isNotBlank()) { "No readable text. Scanned PDFs require OCR." }
    currentUri=uri
    documentName=contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { if(it.moveToFirst())it.getString(0) else null } ?: "Document"
    documentTitle.text=documentName
    val old=JSONArray(prefs.getString("recent","[]") ?: "[]");val recent=JSONArray().put(uri.toString())
    for(i in 0 until old.length())if(old.getString(i)!=uri.toString() && recent.length()<15)recent.put(old.getString(i))
    prefs.edit().putString("lastUri",uri.toString()).putString("lastName",documentName).putString("name:"+uri,documentName).putString("recent",recent.toString()).apply()
    text=result;index=0;paginate();index=(bookmark ?: prefs.getInt("position:"+uri+":"+mode,0)).coerceIn(0,pages.lastIndex);reader.visibility=android.view.View.VISIBLE;refreshLibrary();showPage()
   } catch(e:CancellationException){throw e} catch(e:Exception){progress.text=e.message ?: "Cannot open document"}
  }
 }
 private fun readPdf(uri:Uri):String {
  val tmp=java.io.File.createTempFile("document",".pdf",cacheDir)
  try {
   contentResolver.openInputStream(uri)!!.use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
   return PdfRenderer(android.os.ParcelFileDescriptor.open(tmp,android.os.ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
    buildString { for(i in 0 until pdf.pageCount) pdf.openPage(i).use { p -> val s=p.textContents.joinToString("\n"){it.text}; if(s.isNotBlank()) append(s).append("\n\n") else append("[Page ").append(i+1).append(": no extractable text]\n\n") } }
   }
  } finally {tmp.delete()}
 }
 private fun readWord(uri:Uri):String {
  ZipInputStream(contentResolver.openInputStream(uri)!!).use { zip ->
   while(true){val entry=zip.nextEntry ?: break
    if(entry.name=="word/document.xml"){
     val parser=Xml.newPullParser();parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES,true);parser.setInput(zip,null)
     val out=StringBuilder();var inText=false
     while(parser.eventType!=XmlPullParser.END_DOCUMENT){
      when(parser.eventType){
       XmlPullParser.START_TAG -> when(parser.name){"t"->inText=true;"tab"->out.append(" ");"br"->out.append("\n")}
       XmlPullParser.TEXT -> if(inText)out.append(parser.text)
       XmlPullParser.END_TAG -> when(parser.name){"t"->inText=false;"p"->out.append("\n\n")}
      }
      require(out.length<5000000){"Document too large"};parser.next()
     };return out.toString()
    }
   }
  };error("Not a valid DOCX document")
 }
 private fun layout(s:String)=StaticLayout.Builder.obtain(s,0,s.length,TextPaint(Paint.ANTI_ALIAS_FLAG).apply {textSize=font;color=Color.WHITE;typeface=Typeface.create("sans-serif",Typeface.NORMAL)},528).setIncludePad(false).setLineSpacing(5f,1f).build()
 private fun paginate(){
  if(mode==1){pages=text.split(Regex("\\s+")).filter{it.isNotBlank()};index=index.coerceIn(0,pages.lastIndex.coerceAtLeast(0));return}
  val l=layout(text);val result=mutableListOf<String>();var start=0
  while(start<l.lineCount){var end=start+1;while(end<l.lineCount && l.getLineBottom(end)-l.getLineTop(start)<=460)end++
   result.add(text.substring(l.getLineStart(start),l.getLineEnd(end-1)).trim());start=end
  };pages=result;index=index.coerceIn(0,(pages.size-1).coerceAtLeast(0))
 }
 private fun resize(delta:Float){if(mode==3){figureZoom=(figureZoom+delta/16f).coerceIn(1f,3f);showFigure();return};if(text.isBlank())return;val fraction=index.toFloat()/pages.size.coerceAtLeast(1);font=(font+delta).coerceIn(24f,52f);paginate();index=(fraction*pages.size).toInt().coerceIn(0,pages.lastIndex);showPage()}
 private fun move(delta:Int){if(mode==3){if(figures.isNotEmpty()){figureIndex=(figureIndex+delta).coerceIn(0,figures.lastIndex);figureZoom=1f;showFigure()};return};if(pages.isEmpty())return;index=(index+delta).coerceIn(0,pages.lastIndex);showPage()}
 private fun enterFigures(){
  val uri=currentUri ?: prefs.getString("lastUri",null)?.let{Uri.parse(it)}
  if(uri==null){Toast.makeText(this,"Open a PDF or Word document first",Toast.LENGTH_SHORT).show();return}
  timer?.cancel();timer=null;figureJob?.cancel();val generation=++figureGeneration
  mode=3;reader.visibility=android.view.View.VISIBLE;progress.text="Extracting figures…"
  figureJob=scope.launch {
   try {
    val result=withContext(Dispatchers.IO){extractFigures(uri)}
    if(generation!=figureGeneration)return@launch
    figures=result;figureIndex=0;figureZoom=1f
    if(figures.isEmpty()){progress.text="No embedded images found";mode=0;Toast.makeText(this@MainActivity,"No embedded images found",Toast.LENGTH_LONG).show()}else showFigure()
   }catch(e:CancellationException){throw e}catch(e:Exception){if(generation==figureGeneration){mode=0;progress.text="Figures: "+(e.message ?: "Cannot extract images")}}
  }
 }
 private suspend fun extractFigures(uri:Uri):List<java.io.File>{
  val dir=java.io.File(cacheDir,"figures-"+java.util.UUID.randomUUID());dir.mkdirs()
  val result=mutableListOf<java.io.File>()
  fun save(b:Bitmap){try{val scale=minOf(1f,1200f/maxOf(b.width,b.height));val scaled=if(scale<1f)Bitmap.createScaledBitmap(b,(b.width*scale).toInt().coerceAtLeast(1),(b.height*scale).toInt().coerceAtLeast(1),true)else b;try{val file=java.io.File(dir,"${result.size}.png");file.outputStream().use{scaled.compress(Bitmap.CompressFormat.PNG,100,it)};result.add(file)}finally{if(scaled!==b)scaled.recycle()}}finally{b.recycle()}}
  val mime=contentResolver.getType(uri)
  if(mime=="application/pdf" || uri.toString().endsWith(".pdf",true)){
   com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(applicationContext)
   contentResolver.openInputStream(uri)!!.use{input->
    com.tom_roush.pdfbox.pdmodel.PDDocument.load(input).use{doc->
     val seen=java.util.Collections.newSetFromMap(java.util.IdentityHashMap<com.tom_roush.pdfbox.cos.COSBase,Boolean>())
     fun scan(res:com.tom_roush.pdfbox.pdmodel.PDResources?,depth:Int){
      if(res==null || depth>12 || result.size>=200)return
      for(name in res.xObjectNames){if(result.size>=200)break;val obj=try{res.getXObject(name)}catch(_:Exception){continue};if(!seen.add(obj.cosObject))continue
       if(obj is com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject){if(obj.width>=64 && obj.height>=64 && obj.width.toLong()*obj.height<=30000000L){try{obj.image?.let{save(it)}}catch(_:Exception){}}}
       else if(obj is com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject)scan(obj.resources,depth+1)
      }
     }
     for(page in doc.pages){currentCoroutineContext().ensureActive();scan(page.resources,0);if(result.size>=200)break}
    }
   }
  }else if(mime!="text/plain"){
   ZipInputStream(contentResolver.openInputStream(uri)!!).use{zip->while(result.size<200){currentCoroutineContext().ensureActive();val entry=zip.nextEntry ?: break;if(!entry.isDirectory && entry.name.startsWith("word/media/")){
    val bytes=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192);var n:Int
    while(zip.read(buffer).also{n=it}>0){if(bytes.size()+n>24000000)break;bytes.write(buffer,0,n)}
    val data=bytes.toByteArray();val opts=BitmapFactory.Options().apply{inJustDecodeBounds=true};BitmapFactory.decodeByteArray(data,0,data.size,opts);if(opts.outWidth>0 && opts.outHeight>0){opts.inJustDecodeBounds=false;opts.inSampleSize=1;while(maxOf(opts.outWidth,opts.outHeight)/opts.inSampleSize>1600)opts.inSampleSize*=2;BitmapFactory.decodeByteArray(data,0,data.size,opts)?.let{save(it)}}
   };zip.closeEntry()}}
  }
  return result
 }
 private fun showFigure(){
  if(figures.isEmpty())return
  val source=BitmapFactory.decodeFile(figures[figureIndex].absolutePath) ?: return
  val frame=Bitmap.createBitmap(600,600,Bitmap.Config.ARGB_8888);val c=Canvas(frame);c.drawColor(Color.BLACK)
  val p=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG);p.color=Color.LTGRAY;p.textSize=22f
  c.drawText("Figure ${figureIndex+1} / ${figures.size}",24f,35f,p)
  val scale=minOf(560f/source.width,480f/source.height)*figureZoom;val w=source.width*scale;val h=source.height*scale
  c.save();c.clipRect(20f,50f,580f,530f);c.drawBitmap(source,null,RectF(300f-w/2,290f-h/2,300f+w/2,290f+h/2),p);c.restore();source.recycle()
  c.drawText("Select: next   •   ${figureZoom}x",24f,570f,p)
  figureFrame=frame;preview.setImageBitmap(frame);progress.text="Figure ${figureIndex+1} of ${figures.size}";bar.progress=((figureIndex+1)*1000L/figures.size).toInt()
  scope.launch{sendLock.withLock{try{app.glasses.sink()?.send(frame)}catch(e:CancellationException){throw e}catch(e:Exception){status.text="Display: "+e.message}}}
 }
 private fun showWelcome(){
  val bitmap=Bitmap.createBitmap(600,600,Bitmap.Config.ARGB_8888)
  val canvas=Canvas(bitmap);canvas.drawColor(Color.BLACK)
  val p=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.WHITE;textAlign=Paint.Align.CENTER;textSize=54f}
  canvas.drawText("DocLens",300f,245f,p);p.textSize=30f;p.color=mint
  canvas.drawText("Display connected",300f,310f,p);p.color=Color.WHITE;p.textSize=26f
  canvas.drawText("Open a document on your phone",300f,365f,p)
  scope.launch { sendLock.withLock { try { val sink=app.glasses.sink() ?: return@withLock; sink.send(bitmap) } catch(e:CancellationException){throw e} catch(e:Exception){status.text="Display: "+e.message} } }
 }
 private fun showPage(){
  if(pages.isEmpty())return
  val bitmap=Bitmap.createBitmap(600,600,Bitmap.Config.ARGB_8888)
  val canvas=Canvas(bitmap);canvas.drawColor(Color.BLACK)
  val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.LTGRAY;textSize=22f}
  canvas.drawText("DocLens   "+(index+1)+" / "+pages.size,36f,40f,paint)
  if(mode==1){val word=pages[index];val wp=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.WHITE;textSize=64f;textAlign=Paint.Align.CENTER};while(wp.measureText(word)>528 && wp.textSize>12)wp.textSize-=2;canvas.drawText(word,300f,310f,wp)}else{canvas.save();canvas.translate(36f,66f);layout(pages[index]).draw(canvas);canvas.restore()}
  canvas.drawText("Select to continue",36f,570f,paint)
  preview.setImageBitmap(bitmap);progress.text="Section "+(index+1)+" of "+pages.size
  bar.progress=((index+1)*1000L/pages.size).toInt();currentUri?.let{prefs.edit().putInt("position:"+it+":"+mode,index).apply()}
  scope.launch { sendLock.withLock { try { app.glasses.sink()?.send(bitmap) } catch(e:CancellationException){throw e} catch(e:Exception){status.text="Display: "+e.message} } }
 }
 override fun onDestroy(){app.advance=null;scope.cancel();super.onDestroy()}
}