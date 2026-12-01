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
 private var pages = listOf<String>()
 private var index = 0
 private var font = 32f
 private var timer: Job? = null
 private var load: Job? = null
 private lateinit var status: TextView
 private lateinit var preview: ImageView
 private lateinit var progress: TextView
 private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if(uri != null) open(uri) }
 private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if(it) app.glasses.connect(this) else status.text="Nearby devices permission required" }
 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState)
  val root = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(24,16,24,16) }
  val scroll = ScrollView(this).apply { addView(root); setOnApplyWindowInsetsListener { v,i -> val b=i.getInsets(WindowInsets.Type.systemBars()); v.setPadding(b.left,b.top,b.right,b.bottom); i } }
  setContentView(scroll)
  fun label(s:String, size:Float=16f)=TextView(this).apply { this.text=s; textSize=size; root.addView(this) }
  fun button(s:String, action:()->Unit)=Button(this).apply { this.text=s; isAllCaps=false; setOnClickListener { action() }; root.addView(this) }
  label("DocLens",30f)
  status=label("Ready")
  button("Connect / disconnect glasses") { if(app.glasses.status.value.ready || app.glasses.status.value.waiting) app.glasses.close("Disconnected") else if(checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)==PackageManager.PERMISSION_GRANTED) app.glasses.connect(this) else permission.launch(Manifest.permission.BLUETOOTH_CONNECT) }
  button("Open PDF or Word document") { picker.launch(arrayOf("application/pdf","application/vnd.openxmlformats-officedocument.wordprocessingml.document")) }
  progress=label("No document")
  preview=ImageView(this).apply { adjustViewBounds=true; root.addView(this,LinearLayout.LayoutParams(-1,-2)) }
  button("Previous") { move(-1) }
  button("Next") { move(1) }
  button("Smaller text") { resize(-4f) }
  button("Larger text") { resize(4f) }
  val speed=SeekBar(this).apply { max=25; progress=7; root.addView(this) }
  label("Auto advance interval: 3–28 seconds")
  button("Start / stop auto advance") { if(timer!=null){timer?.cancel();timer=null} else timer=scope.launch { while(isActive && index<pages.lastIndex){delay((speed.progress+3)*1000L);move(1)};timer=null } }
  app.advance={move(1)}
  scope.launch { app.glasses.status.collect { status.text=it.message; if(it.ready) showPage() } }
 }
 private fun open(uri:Uri) {
  timer?.cancel();timer=null;load?.cancel()
  load=scope.launch {
   progress.text="Reading document…"
   try {
    val result=withContext(Dispatchers.IO) {
     val mime=contentResolver.getType(uri)
     if(mime=="application/pdf" || uri.toString().endsWith(".pdf",true)) readPdf(uri) else readWord(uri)
    }
    require(result.isNotBlank()) { "No readable text. Scanned PDFs require OCR." }
    text=result;index=0;paginate();showPage()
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
  val l=layout(text);val result=mutableListOf<String>();var start=0
  while(start<l.lineCount){var end=start+1;while(end<l.lineCount && l.getLineBottom(end)-l.getLineTop(start)<=460)end++
   result.add(text.substring(l.getLineStart(start),l.getLineEnd(end-1)).trim());start=end
  };pages=result;index=index.coerceIn(0,(pages.size-1).coerceAtLeast(0))
 }
 private fun resize(delta:Float){if(text.isBlank())return;val fraction=index.toFloat()/pages.size.coerceAtLeast(1);font=(font+delta).coerceIn(24f,52f);paginate();index=(fraction*pages.size).toInt().coerceIn(0,pages.lastIndex);showPage()}
 private fun move(delta:Int){if(pages.isEmpty())return;index=(index+delta).coerceIn(0,pages.lastIndex);showPage()}
 private fun showPage(){
  if(pages.isEmpty())return
  val bitmap=Bitmap.createBitmap(600,600,Bitmap.Config.ARGB_8888)
  val canvas=Canvas(bitmap);canvas.drawColor(Color.BLACK)
  val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.LTGRAY;textSize=22f}
  canvas.drawText("DocLens   "+(index+1)+" / "+pages.size,36f,40f,paint)
  canvas.save();canvas.translate(36f,66f);layout(pages[index]).draw(canvas);canvas.restore()
  canvas.drawText("Select to continue",36f,570f,paint)
  preview.setImageBitmap(bitmap);progress.text="Section "+(index+1)+" of "+pages.size
  scope.launch { sendLock.withLock { try { app.glasses.sink()?.send(bitmap) } catch(e:CancellationException){throw e} catch(e:Exception){status.text="Display: "+e.message} } }
 }
 override fun onDestroy(){app.advance=null;scope.cancel();super.onDestroy()}
}