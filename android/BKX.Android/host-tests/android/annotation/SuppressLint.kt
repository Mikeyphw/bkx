package android.annotation

/** Host-only annotation signature. No Android runtime or platform behavior is simulated. */
@Retention(AnnotationRetention.BINARY)
annotation class SuppressLint(vararg val value: String)
