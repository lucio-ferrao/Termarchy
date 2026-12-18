/*
 * O cliente RDP do separador "Ecrã do PC": o núcleo do FreeRDP por trás de umas poucas chamadas JNI de
 * com.mrndtvndv.term.rdp.RdpNative. Uma ligação por handle; nativeRun liga e corre-a na thread que o chama até
 * acabar, desenhando no Bitmap do Android que RdpCallbacks.onResize entrega e dizendo às callbacks o que mudou. A
 * entrada vem de qualquer outra thread. O certificado do servidor só é aceite se o seu SHA-256 for o dado: o FreeRDP
 * compara a impressão digital, recusa qualquer outro certificado e não pergunta nada a ninguém.
 */

#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>

#include <android/bitmap.h>

#include <winpr/synch.h>
#include <freerdp/freerdp.h>
#include <freerdp/client.h>
#include <freerdp/client/channels.h>
#include <freerdp/channels/channels.h>
#include <freerdp/codec/color.h>
#include <freerdp/gdi/gdi.h>
#include <freerdp/graphics.h>
#include <freerdp/settings.h>


typedef struct
{
	rdpClientContext common;
	jobject callbacks; /* referência global às RdpCallbacks */
	jobject bitmap;    /* referência global ao Bitmap onde se desenha, ou NULL */
	volatile int connected;
	char error[256]; /* uma razão nossa para o fim, antes da do FreeRDP */
} TermarchyContext;

typedef struct
{
	rdpPointer pointer;
	UINT32* pixels; /* ARGB, como as cores int do Android */
} TermarchyPointer;

static JavaVM* gVm;
static pthread_key_t gDetachKey;
static jmethodID gOnConnected;
static jmethodID gOnResize;
static jmethodID gOnFrame;
static jmethodID gOnPointer;
static jmethodID gOnPointerDefault;
static jmethodID gOnPointerPosition;

static void detach_thread(void* unused)
{
	(void)unused;
	(*gVm)->DetachCurrentThread(gVm);
}

/* O JNIEnv desta thread, ligada à VM da primeira vez e desligada quando a thread acaba. */
static JNIEnv* thread_env(void)
{
	JNIEnv* env = NULL;
	if ((*gVm)->GetEnv(gVm, (void**)&env, JNI_VERSION_1_6) == JNI_OK)
		return env;
	if ((*gVm)->AttachCurrentThread(gVm, &env, NULL) != JNI_OK)
		return NULL;
	pthread_setspecific(gDetachKey, env);
	return env;
}

static void clear_exception(JNIEnv* env)
{
	if ((*env)->ExceptionCheck(env))
	{
		(*env)->ExceptionDescribe(env);
		(*env)->ExceptionClear(env);
	}
}

/*
 * Os métodos das callbacks e a VM, uma só vez. O JNI_OnLoad é o do WinPR: guarda a VM para as suas próprias chamadas
 * ao Java (conversão de texto, fuso horário).
 */
static BOOL init_once(JNIEnv* env, jobject callbacks)
{
	static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
	static BOOL done = FALSE;
	pthread_mutex_lock(&lock);
	if (!done && (*env)->GetJavaVM(env, &gVm) == JNI_OK &&
	    pthread_key_create(&gDetachKey, detach_thread) == 0)
	{
		jclass type = (*env)->GetObjectClass(env, callbacks);
		gOnConnected = (*env)->GetMethodID(env, type, "onConnected", "()V");
		gOnResize = (*env)->GetMethodID(env, type, "onResize", "(II)Landroid/graphics/Bitmap;");
		gOnFrame = (*env)->GetMethodID(env, type, "onFrame", "(IIII)V");
		gOnPointer = (*env)->GetMethodID(env, type, "onPointer", "([IIIII)V");
		gOnPointerDefault = (*env)->GetMethodID(env, type, "onPointerDefault", "()V");
		gOnPointerPosition = (*env)->GetMethodID(env, type, "onPointerPosition", "(II)V");
		(*env)->DeleteLocalRef(env, type);
		done = gOnConnected && gOnResize && gOnFrame && gOnPointer && gOnPointerDefault &&
		       gOnPointerPosition;
		clear_exception(env);
	}
	pthread_mutex_unlock(&lock);
	return done;
}

/* ---- desenho ---------------------------------------------------------------------------------------------- */

/* Copia o retângulo do quadro do FreeRDP (RGBA, como o Bitmap) para o Bitmap; falso se não há Bitmap. */
static BOOL copy_to_bitmap(JNIEnv* env, TermarchyContext* ctx, INT32 x, INT32 y, INT32 w, INT32 h)
{
	rdpGdi* gdi = ctx->common.context.gdi;
	if (!ctx->bitmap || !gdi || !gdi->primary_buffer)
		return FALSE;
	AndroidBitmapInfo info;
	void* pixels = NULL;
	if (AndroidBitmap_getInfo(env, ctx->bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS)
		return FALSE;
	const INT32 right = MIN(x + w, MIN((INT32)info.width, gdi->width));
	const INT32 bottom = MIN(y + h, MIN((INT32)info.height, gdi->height));
	x = MAX(x, 0);
	y = MAX(y, 0);
	if (right <= x || bottom <= y)
		return FALSE;
	if (AndroidBitmap_lockPixels(env, ctx->bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
		return FALSE;
	const size_t rowBytes = 4ull * (size_t)(right - x);
	for (INT32 row = y; row < bottom; row++)
	{
		memcpy((BYTE*)pixels + (size_t)row * info.stride + 4ull * (size_t)x,
		       gdi->primary_buffer + (size_t)row * gdi->stride + 4ull * (size_t)x, rowBytes);
	}
	AndroidBitmap_unlockPixels(env, ctx->bitmap);
	(*env)->CallVoidMethod(env, ctx->callbacks, gOnFrame, x, y, right - x, bottom - y);
	clear_exception(env);
	return TRUE;
}

/* Um Bitmap do tamanho do ambiente de trabalho, pedido às callbacks e cheio com o quadro inteiro. */
static void new_bitmap(TermarchyContext* ctx)
{
	JNIEnv* env = thread_env();
	rdpGdi* gdi = ctx->common.context.gdi;
	if (!env || !gdi)
		return;
	if (ctx->bitmap)
	{
		(*env)->DeleteGlobalRef(env, ctx->bitmap);
		ctx->bitmap = NULL;
	}
	jobject bitmap = (*env)->CallObjectMethod(env, ctx->callbacks, gOnResize, gdi->width, gdi->height);
	clear_exception(env);
	if (!bitmap)
		return;
	ctx->bitmap = (*env)->NewGlobalRef(env, bitmap);
	(*env)->DeleteLocalRef(env, bitmap);
	copy_to_bitmap(env, ctx, 0, 0, gdi->width, gdi->height);
}

static BOOL begin_paint(rdpContext* context)
{
	HGDI_WND hwnd = context->gdi->primary->hdc->hwnd;
	hwnd->invalid->null = TRUE;
	hwnd->ninvalid = 0;
	return TRUE;
}

/* O quadro está composto: o retângulo à volta do que mudou vai para o Bitmap. */
static BOOL end_paint(rdpContext* context)
{
	TermarchyContext* ctx = (TermarchyContext*)context;
	rdpGdi* gdi = context->gdi;
	if (!gdi || !gdi->primary || !gdi->primary->hdc || !gdi->primary->hdc->hwnd)
		return TRUE;
	HGDI_WND hwnd = gdi->primary->hdc->hwnd;
	if (hwnd->invalid->null || hwnd->ninvalid < 1 || !hwnd->cinvalid)
		return TRUE;
	INT32 x1 = hwnd->cinvalid[0].x;
	INT32 y1 = hwnd->cinvalid[0].y;
	INT32 x2 = x1 + hwnd->cinvalid[0].w;
	INT32 y2 = y1 + hwnd->cinvalid[0].h;
	for (INT32 i = 1; i < hwnd->ninvalid; i++)
	{
		x1 = MIN(x1, hwnd->cinvalid[i].x);
		y1 = MIN(y1, hwnd->cinvalid[i].y);
		x2 = MAX(x2, hwnd->cinvalid[i].x + hwnd->cinvalid[i].w);
		y2 = MAX(y2, hwnd->cinvalid[i].y + hwnd->cinvalid[i].h);
	}
	hwnd->invalid->null = TRUE;
	hwnd->ninvalid = 0;
	JNIEnv* env = thread_env();
	if (env)
		copy_to_bitmap(env, ctx, x1, y1, x2 - x1, y2 - y1);
	return TRUE;
}

static BOOL desktop_resize(rdpContext* context)
{
	rdpSettings* settings = context->settings;
	if (!gdi_resize(context->gdi, freerdp_settings_get_uint32(settings, FreeRDP_DesktopWidth),
	                freerdp_settings_get_uint32(settings, FreeRDP_DesktopHeight)))
		return FALSE;
	new_bitmap((TermarchyContext*)context);
	return TRUE;
}

/* ---- o ponteiro do servidor ------------------------------------------------------------------------------- */

static BOOL pointer_new(rdpContext* context, rdpPointer* pointer)
{
	TermarchyPointer* ptr = (TermarchyPointer*)pointer;
	const size_t size = 4ull * pointer->width * pointer->height;
	ptr->pixels = winpr_aligned_malloc(size ? size : 4, 16);
	if (!ptr->pixels)
		return FALSE;
	/* BGRA em memória é 0xAARRGGBB num int little-endian, a cor do Android */
	if (!freerdp_image_copy_from_pointer_data((BYTE*)ptr->pixels, PIXEL_FORMAT_BGRA32, 0, 0, 0,
	                                          pointer->width, pointer->height, pointer->xorMaskData,
	                                          pointer->lengthXorMask, pointer->andMaskData,
	                                          pointer->lengthAndMask, pointer->xorBpp,
	                                          &context->gdi->palette))
	{
		winpr_aligned_free(ptr->pixels);
		ptr->pixels = NULL;
		return FALSE;
	}
	return TRUE;
}

static void pointer_free(rdpContext* context, rdpPointer* pointer)
{
	(void)context;
	TermarchyPointer* ptr = (TermarchyPointer*)pointer;
	winpr_aligned_free(ptr->pixels);
	ptr->pixels = NULL;
}

static BOOL pointer_set(rdpContext* context, rdpPointer* pointer)
{
	TermarchyContext* ctx = (TermarchyContext*)context;
	TermarchyPointer* ptr = (TermarchyPointer*)pointer;
	JNIEnv* env = thread_env();
	if (!env || !ptr->pixels)
		return TRUE;
	const jsize count = (jsize)(pointer->width * pointer->height);
	jintArray pixels = (*env)->NewIntArray(env, count);
	if (!pixels)
	{
		clear_exception(env);
		return TRUE;
	}
	(*env)->SetIntArrayRegion(env, pixels, 0, count, (const jint*)ptr->pixels);
	(*env)->CallVoidMethod(env, ctx->callbacks, gOnPointer, pixels, (jint)pointer->width,
	                       (jint)pointer->height, (jint)pointer->xPos, (jint)pointer->yPos);
	clear_exception(env);
	(*env)->DeleteLocalRef(env, pixels);
	return TRUE;
}

static BOOL pointer_set_null(rdpContext* context)
{
	TermarchyContext* ctx = (TermarchyContext*)context;
	JNIEnv* env = thread_env();
	if (!env)
		return TRUE;
	(*env)->CallVoidMethod(env, ctx->callbacks, gOnPointer, NULL, 0, 0, 0, 0);
	clear_exception(env);
	return TRUE;
}

static BOOL pointer_set_default(rdpContext* context)
{
	TermarchyContext* ctx = (TermarchyContext*)context;
	JNIEnv* env = thread_env();
	if (!env)
		return TRUE;
	(*env)->CallVoidMethod(env, ctx->callbacks, gOnPointerDefault);
	clear_exception(env);
	return TRUE;
}

static BOOL pointer_set_position(rdpContext* context, UINT32 x, UINT32 y)
{
	TermarchyContext* ctx = (TermarchyContext*)context;
	JNIEnv* env = thread_env();
	if (!env)
		return TRUE;
	(*env)->CallVoidMethod(env, ctx->callbacks, gOnPointerPosition, (jint)x, (jint)y);
	clear_exception(env);
	return TRUE;
}

/* ---- ligação ---------------------------------------------------------------------------------------------- */

static void on_channel_connected(void* context, const ChannelConnectedEventArgs* e)
{
	freerdp_client_OnChannelConnectedEventHandler(context, e);
}

static void on_channel_disconnected(void* context, const ChannelDisconnectedEventArgs* e)
{
	freerdp_client_OnChannelDisconnectedEventHandler(context, e);
}

static BOOL pre_connect(freerdp* instance)
{
	rdpContext* context = instance->context;
	if (PubSub_SubscribeChannelConnected(context->pubSub, on_channel_connected) < 0)
		return FALSE;
	if (PubSub_SubscribeChannelDisconnected(context->pubSub, on_channel_disconnected) < 0)
		return FALSE;
	return TRUE;
}

static BOOL post_connect(freerdp* instance)
{
	rdpContext* context = instance->context;
	TermarchyContext* ctx = (TermarchyContext*)context;
	/* RGBA em memória, como um Bitmap ARGB_8888 */
	if (!gdi_init(instance, PIXEL_FORMAT_RGBA32))
		return FALSE;
	rdpPointer pointer = { 0 };
	pointer.size = sizeof(TermarchyPointer);
	pointer.New = pointer_new;
	pointer.Free = pointer_free;
	pointer.Set = pointer_set;
	pointer.SetNull = pointer_set_null;
	pointer.SetDefault = pointer_set_default;
	pointer.SetPosition = pointer_set_position;
	graphics_register_pointer(context->graphics, &pointer);
	context->update->BeginPaint = begin_paint;
	context->update->EndPaint = end_paint;
	context->update->DesktopResize = desktop_resize;
	new_bitmap(ctx);
	ctx->connected = 1;
	JNIEnv* env = thread_env();
	if (env)
	{
		(*env)->CallVoidMethod(env, ctx->callbacks, gOnConnected);
		clear_exception(env);
	}
	return TRUE;
}

static void post_disconnect(freerdp* instance)
{
	rdpContext* context = instance->context;
	TermarchyContext* ctx = (TermarchyContext*)context;
	ctx->connected = 0;
	PubSub_UnsubscribeChannelConnected(context->pubSub, on_channel_connected);
	PubSub_UnsubscribeChannelDisconnected(context->pubSub, on_channel_disconnected);
	gdi_free(instance);
}

/* Um certificado cuja impressão digital não é a dada chega aqui: é recusado, sem perguntar a ninguém. */
static DWORD refuse_certificate(freerdp* instance, const char* host, UINT16 port, const char* common_name,
                                const char* subject, const char* issuer, const char* fingerprint,
                                DWORD flags)
{
	(void)port;
	(void)common_name;
	(void)subject;
	(void)issuer;
	(void)flags;
	TermarchyContext* ctx = (TermarchyContext*)instance->context;
	(void)snprintf(ctx->error, sizeof(ctx->error),
	               "The certificate of %s is not the one announced (SHA-256 %s)", host,
	               fingerprint ? fingerprint : "unknown");
	return 0;
}

static DWORD refuse_changed_certificate(freerdp* instance, const char* host, UINT16 port,
                                        const char* common_name, const char* subject,
                                        const char* issuer, const char* new_fingerprint,
                                        const char* old_subject, const char* old_issuer,
                                        const char* old_fingerprint, DWORD flags)
{
	(void)old_subject;
	(void)old_issuer;
	(void)old_fingerprint;
	return refuse_certificate(instance, host, port, common_name, subject, issuer, new_fingerprint,
	                          flags);
}

/* As credenciais são dadas antes de ligar; não se pergunta nada a ninguém. */
static BOOL no_prompt(freerdp* instance, char** username, char** password, char** domain,
                      rdp_auth_reason reason)
{
	(void)username;
	(void)password;
	(void)domain;
	(void)reason;
	TermarchyContext* ctx = (TermarchyContext*)instance->context;
	(void)snprintf(ctx->error, sizeof(ctx->error), "The server asked for other credentials");
	return FALSE;
}

static BOOL client_new(freerdp* instance, rdpContext* context)
{
	(void)context;
	instance->PreConnect = pre_connect;
	instance->PostConnect = post_connect;
	instance->PostDisconnect = post_disconnect;
	instance->VerifyCertificateEx = refuse_certificate;
	instance->VerifyChangedCertificateEx = refuse_changed_certificate;
	instance->AuthenticateEx = no_prompt;
	return TRUE;
}

static void client_free(freerdp* instance, rdpContext* context)
{
	(void)instance;
	(void)context;
}

static TermarchyContext* context_of(jlong handle)
{
	return (TermarchyContext*)(intptr_t)handle;
}

JNIEXPORT jlong JNICALL Java_com_mrndtvndv_term_rdp_RdpNative_nativeNew(JNIEnv* env, jclass clazz,
                                                                         jobject callbacks)
{
	(void)clazz;
	if (!init_once(env, callbacks))
		return 0;
	RDP_CLIENT_ENTRY_POINTS entry = { 0 };
	entry.Version = RDP_CLIENT_INTERFACE_VERSION;
	entry.Size = sizeof(RDP_CLIENT_ENTRY_POINTS_V1);
	entry.ContextSize = sizeof(TermarchyContext);
	entry.ClientNew = client_new;
	entry.ClientFree = client_free;
	rdpContext* context = freerdp_client_context_new(&entry);
	if (!context)
		return 0;
	TermarchyContext* ctx = (TermarchyContext*)context;
	ctx->callbacks = (*env)->NewGlobalRef(env, callbacks);
	return (jlong)(intptr_t)ctx;
}

static BOOL set_string(rdpSettings* settings, FreeRDP_Settings_Keys_String key, JNIEnv* env,
                       jstring value)
{
	if (!value)
		return freerdp_settings_set_string(settings, key, NULL);
	const char* chars = (*env)->GetStringUTFChars(env, value, NULL);
	if (!chars)
		return FALSE;
	const BOOL ok = freerdp_settings_set_string(settings, key, chars);
	(*env)->ReleaseStringUTFChars(env, value, chars);
	return ok;
}

static BOOL configure(JNIEnv* env, rdpSettings* settings, jstring host, jint port, jstring user,
                      jstring password, jstring sha256, jint width, jint height, jstring configDir)
{
	char fingerprints[96] = { 0 };
	const char* hash = (*env)->GetStringUTFChars(env, sha256, NULL);
	if (!hash)
		return FALSE;
	(void)snprintf(fingerprints, sizeof(fingerprints), "sha256:%s", hash);
	(*env)->ReleaseStringUTFChars(env, sha256, hash);

	return set_string(settings, FreeRDP_ServerHostname, env, host) &&
	       freerdp_settings_set_uint32(settings, FreeRDP_ServerPort, (UINT32)port) &&
	       set_string(settings, FreeRDP_Username, env, user) &&
	       set_string(settings, FreeRDP_Password, env, password) &&
	       set_string(settings, FreeRDP_ConfigPath, env, configDir) &&
	       freerdp_settings_set_string(settings, FreeRDP_CertificateAcceptedFingerprints,
	                                   fingerprints) &&
	       freerdp_settings_set_bool(settings, FreeRDP_AutoDenyCertificate, TRUE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_AutoAcceptCertificate, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_IgnoreCertificate, FALSE) &&
	       freerdp_settings_set_uint32(settings, FreeRDP_DesktopWidth, (UINT32)width) &&
	       freerdp_settings_set_uint32(settings, FreeRDP_DesktopHeight, (UINT32)height) &&
	       freerdp_settings_set_uint32(settings, FreeRDP_ColorDepth, 32) &&
	       freerdp_settings_set_bool(settings, FreeRDP_SoftwareGdi, TRUE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_SupportGraphicsPipeline, TRUE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_GfxH264, TRUE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_GfxAVC444, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_GfxAVC444v2, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_RemoteFxCodec, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_AudioPlayback, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_AudioCapture, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_RedirectClipboard, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_DeviceRedirection, FALSE) &&
	       /* O rdpdr vai compilado só porque a deteção automática da rede o exige (o KRdp manda
	        * mensagens pelo canal de controlo); nenhum dispositivo é partilhado com o servidor. */
	       freerdp_settings_set_string(settings, FreeRDP_DrivesToRedirect, NULL) &&
	       freerdp_settings_set_bool(settings, FreeRDP_RedirectDrives, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_RedirectHomeDrive, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_RedirectSerialPorts, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_RedirectParallelPorts, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_RedirectSmartCards, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_RedirectPrinters, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_AutoReconnectionEnabled, FALSE) &&
	       freerdp_settings_set_bool(settings, FreeRDP_UnicodeInput, TRUE);
}

/* A razão do fim da ligação, ou NULL quando foi pedido (nativeStop) ou acabou sem nenhuma. */
static jstring end_reason(JNIEnv* env, TermarchyContext* ctx, BOOL connected)
{
	if (ctx->error[0])
		return (*env)->NewStringUTF(env, ctx->error);
	const UINT32 code = freerdp_get_last_error(&ctx->common.context);
	if (code == FREERDP_ERROR_SUCCESS || code == FREERDP_ERROR_CONNECT_CANCELLED)
		return connected ? NULL : (*env)->NewStringUTF(env, "The connection failed");
	char message[320];
	(void)snprintf(message, sizeof(message), "%s (%s)", freerdp_get_last_error_string(code),
	               freerdp_get_last_error_name(code));
	return (*env)->NewStringUTF(env, message);
}

JNIEXPORT jstring JNICALL Java_com_mrndtvndv_term_rdp_RdpNative_nativeRun(
    JNIEnv* env, jclass clazz, jlong handle, jstring host, jint port, jstring user, jstring password,
    jstring sha256, jint width, jint height, jstring configDir)
{
	(void)clazz;
	TermarchyContext* ctx = context_of(handle);
	rdpContext* context = &ctx->common.context;
	freerdp* instance = context->instance;
	ctx->error[0] = '\0';
	if (!configure(env, context->settings, host, port, user, password, sha256, width, height,
	               configDir))
		return (*env)->NewStringUTF(env, "Could not set up the connection");

	const BOOL connected = freerdp_connect(instance);
	if (connected)
	{
		HANDLE handles[MAXIMUM_WAIT_OBJECTS] = { 0 };
		while (!freerdp_shall_disconnect_context(context))
		{
			const DWORD count = freerdp_get_event_handles(context, handles, ARRAYSIZE(handles));
			if (count == 0)
				break;
			if (WaitForMultipleObjects(count, handles, FALSE, INFINITE) == WAIT_FAILED)
				break;
			if (!freerdp_check_event_handles(context))
				break;
		}
	}
	jstring reason = end_reason(env, ctx, connected);
	freerdp_disconnect(instance);
	if (ctx->bitmap)
	{
		(*env)->DeleteGlobalRef(env, ctx->bitmap);
		ctx->bitmap = NULL;
	}
	return reason;
}

/* Acaba a ligação a partir de outra thread: nativeRun volta pouco depois. */
JNIEXPORT void JNICALL Java_com_mrndtvndv_term_rdp_RdpNative_nativeStop(JNIEnv* env, jclass clazz,
                                                                         jlong handle)
{
	(void)env;
	(void)clazz;
	freerdp_abort_connect_context(&context_of(handle)->common.context);
}

/* Depois de nativeRun ter voltado. */
JNIEXPORT void JNICALL Java_com_mrndtvndv_term_rdp_RdpNative_nativeFree(JNIEnv* env, jclass clazz,
                                                                         jlong handle)
{
	(void)clazz;
	TermarchyContext* ctx = context_of(handle);
	jobject callbacks = ctx->callbacks;
	freerdp_client_context_free(&ctx->common.context);
	(*env)->DeleteGlobalRef(env, callbacks);
}

/* ---- entrada ---------------------------------------------------------------------------------------------- */

static rdpInput* input_of(jlong handle)
{
	TermarchyContext* ctx = context_of(handle);
	return ctx->connected ? ctx->common.context.input : NULL;
}

JNIEXPORT void JNICALL Java_com_mrndtvndv_term_rdp_RdpNative_nativeMouse(JNIEnv* env, jclass clazz,
                                                                          jlong handle, jint flags,
                                                                          jint x, jint y)
{
	(void)env;
	(void)clazz;
	rdpInput* input = input_of(handle);
	if (input)
		(void)freerdp_input_send_mouse_event(input, (UINT16)flags, (UINT16)MAX(0, MIN(x, UINT16_MAX)),
		                                     (UINT16)MAX(0, MIN(y, UINT16_MAX)));
}

/* [scancode] como o RDP_SCANCODE do FreeRDP: o código, com 0x100 numa tecla estendida. */
JNIEXPORT void JNICALL Java_com_mrndtvndv_term_rdp_RdpNative_nativeKey(JNIEnv* env, jclass clazz,
                                                                        jlong handle, jboolean down,
                                                                        jint scancode)
{
	(void)env;
	(void)clazz;
	rdpInput* input = input_of(handle);
	if (input)
		(void)freerdp_input_send_keyboard_event_ex(input, down, FALSE, (UINT32)scancode);
}

/* Uma unidade UTF-16 de texto, premida ou largada. */
JNIEXPORT void JNICALL Java_com_mrndtvndv_term_rdp_RdpNative_nativeUnicode(JNIEnv* env, jclass clazz,
                                                                            jlong handle,
                                                                            jboolean down, jint code)
{
	(void)env;
	(void)clazz;
	rdpInput* input = input_of(handle);
	if (input)
		(void)freerdp_input_send_unicode_keyboard_event(input, down ? 0 : KBD_FLAGS_RELEASE,
		                                                (UINT16)code);
}
