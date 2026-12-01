package app.doclens
import android.app.Application
class ReaderApp : Application() {
 internal val glasses by lazy { GlassesConnection(this) }
 internal var advance: (() -> Unit)? = null
}