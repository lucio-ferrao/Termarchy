# Add project specific ProGuard/R8 rules here.

# Keep symbol name mappings matching the main app structure
-dontobfuscate

# These methods are invoked from the native SSH dispatcher through JNI.
-keep class com.termux.terminal.GhosttySessionWorker {
    public void onNativeSshOutput(byte[]);
    public void onNativeSshClosed();
}

# The native SSH authentication calls sign(byte[]) on the signer it is given (a lambda), through JNI: R8 must not merge
# or outline that method.
-keep interface com.termux.terminal.GhosttyNative$SshSigner { *; }
-keep class * implements com.termux.terminal.GhosttyNative$SshSigner {
    public byte[] sign(byte[]);
}

# Prevent warnings for optional security/crypto providers
-dontwarn org.openjsse.**
-dontwarn sun.security.x509.X509Key

# The tiles of Viewarchy's display get their terminal's output from native code, by name.
-keep class com.mrndtvndv.term.display.TileOutput {
    public void onNativeSshOutput(byte[]);
    public void onNativeSshClosed();
}
