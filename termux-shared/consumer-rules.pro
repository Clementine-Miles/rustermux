
# Activity Manager dispatch is located by its JNI name and byte-array signature.
-keepclassmembers class com.termux.shared.shell.am.AmSocketServer {
    public byte[][] dispatch(byte[], int, long);
}
