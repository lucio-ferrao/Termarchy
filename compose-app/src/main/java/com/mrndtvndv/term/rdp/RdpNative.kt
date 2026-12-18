package com.mrndtvndv.term.rdp

import android.graphics.Bitmap

/**
 * O que a libtermarchy-rdp chama, na thread da ligação (a de [RdpNative.nativeRun]). Os nomes e as assinaturas são
 * lidos pelo código nativo: não mudar sem mudar compose-app/src/main/rdp/termarchy_rdp.c.
 */
interface RdpCallbacks {
    /** A ligação está feita e o primeiro quadro já está no Bitmap de [onResize]. */
    fun onConnected()

    /** O ambiente de trabalho tem este tamanho: o Bitmap (ARGB_8888) onde o código nativo vai desenhar, ou null. */
    fun onResize(width: Int, height: Int): Bitmap?

    /** Mudou este retângulo do Bitmap. */
    fun onFrame(x: Int, y: Int, width: Int, height: Int)

    /** O ponteiro do servidor: ARGB, com o ponto ativo em ([hotX], [hotY]); [pixels] null esconde-o. */
    fun onPointer(pixels: IntArray?, width: Int, height: Int, hotX: Int, hotY: Int)

    /** O ponteiro por omissão do sistema. */
    fun onPointerDefault()

    /** O servidor mudou o ponteiro de sítio. */
    fun onPointerPosition(x: Int, y: Int)
}

/**
 * O cliente RDP nativo: o núcleo do FreeRDP 3 e o OpenSSL dentro da libtermarchy-rdp (ver
 * compose-app/src/main/rdp/build-freerdp.sh). Só existe nas compilações arm64-v8a; nas outras [available] é falso.
 */
internal object RdpNative {
    val available: Boolean = try {
        System.loadLibrary("termarchy-rdp")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    /** Uma ligação nova, ainda por fazer; 0 se falhou. */
    @JvmStatic external fun nativeNew(callbacks: RdpCallbacks): Long

    /**
     * Liga e corre a ligação nesta thread até acabar. Só aceita o certificado TLS cujo SHA-256 é [sha256]
     * (hexadecimal).
     * Devolve a razão do fim, ou null quando acabou por [nativeStop] ou sem erro.
     */
    @JvmStatic
    @Suppress("LongParameterList")
    external fun nativeRun(
        handle: Long,
        host: String,
        port: Int,
        user: String,
        password: String,
        sha256: String,
        width: Int,
        height: Int,
        configDir: String,
    ): String?

    /** Acaba a ligação a partir de outra thread; [nativeRun] volta pouco depois. */
    @JvmStatic external fun nativeStop(handle: Long)

    /** Depois de [nativeRun] ter voltado. */
    @JvmStatic external fun nativeFree(handle: Long)

    /** Um evento de rato do RDP (PTR_FLAGS_*) no ponto ([x], [y]) do ambiente de trabalho. */
    @JvmStatic external fun nativeMouse(handle: Long, flags: Int, x: Int, y: Int)

    /** Uma tecla pelo scancode (com 0x100 nas estendidas), premida ou largada. */
    @JvmStatic external fun nativeKey(handle: Long, down: Boolean, scancode: Int)

    /** Uma unidade UTF-16 de texto, premida ou largada. */
    @JvmStatic external fun nativeUnicode(handle: Long, down: Boolean, code: Int)
}
