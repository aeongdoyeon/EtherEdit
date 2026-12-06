package com.ourhome.ledger

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * 음성 인식 엔진 고르기·설정. 삼성 폰의 기본 엔진보다 구글 엔진(헤이 구글과 같은 것)이 한국어를 훨씬 잘 알아들어서,
 * 구글 앱이 있으면 그걸 쓰고 없으면 폰 기본 엔진.
 */
object Speech {
    private const val GOOGLE = "com.google.android.googlequicksearchbox"
    /** 구글 엔진이 이 폰에서 안 되면(언어 미지원·연결 끊김) 기본 엔진으로 */
    @Volatile var avoidGoogle = false
    fun engineError(e: Int) = !avoidGoogle && (e == 11 || e == 12 || e == 13)

    fun engine(ctx: Context): ComponentName? = try {
        ctx.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .map { it.serviceInfo }.firstOrNull { it.packageName == GOOGLE }
            ?.let { ComponentName(it.packageName, it.name) }
    } catch (_: Exception) { null }

    fun create(ctx: Context): SpeechRecognizer =
        (if (avoidGoogle) null else engine(ctx))?.let { try { SpeechRecognizer.createSpeechRecognizer(ctx, it) } catch (_: Exception) { null } }
            ?: SpeechRecognizer.createSpeechRecognizer(ctx)

    fun intent(ctx: Context): Intent {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            .putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // 말 중간에 잠깐 쉬어도 끊지 않게 (빨리 끊기면 반쪽 문장만 인식돼 엉뚱하게 나옴)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1500L)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        // 자주 나오는 이름(카톡 방·사람)을 잘 알아듣게 (안드로이드 13+)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            i.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(PhoneAgent.words(ctx)))
            i.putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
        }
        return i
    }
}
