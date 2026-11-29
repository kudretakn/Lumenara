package dev.lumenara.data

/** Fixed, credential-free categories. Never render an exception's transport message. */
enum class SourceError(val text: String) {
    ADDRESS("Adres bulunamadı. Sağlayıcı adresini kontrol edin."),
    UNAVAILABLE("Sunucu yanıt vermiyor. Biraz sonra tekrar deneyin."),
    CREDENTIALS("Kullanıcı adı veya şifre hatalı. Bilgilerinizi kontrol edin."),
    CREDENTIALS_REQUIRED("Bu adres için kullanıcı adı ve şifre gerekiyor."),
    CONNECTION_LIMIT("Hesabınız başka bir cihazda açık. O cihazdaki oynatmayı kapatıp tekrar deneyin."),
    DISABLED("Sağlayıcı hesabı devre dışı bırakmış."),
    EXPIRED("Hesap süresi dolmuş. Sağlayıcınızla görüşün."),
    EMPTY("Liste boş veya bozuk. Liste adresini kontrol edin."),
    OFFLINE("İnternet bağlantısı yok. TV’nin ağ bağlantısını kontrol edin."),
    TIMEOUT("Bağlantı zaman aşımına uğradı. Tekrar deneyin."),
    TLS("Güvenli bağlantı kurulamadı. TV’nin tarihini ve sağlayıcı adresini kontrol edin."),
    STORAGE("İçerik kaydedilemedi. TV’de boş alanı kontrol edip tekrar deneyin."),
    FAILED("İşlem tamamlanamadı. Adresi kontrol edip tekrar deneyin."),
}

internal fun sourceFailure(category: SourceError, status: Int? = null, message: String = category.text) =
    SourceFailure(message).also {
        it.category = category
        it.httpStatus = status
        it.diagnostic = "SOURCE_${category.name}" + (status?.let { code -> "|HTTP_$code" } ?: "")
    }

internal fun providerFailure(status: Int): SourceFailure = when (status) {
    401 -> sourceFailure(SourceError.CREDENTIALS, status)
    403 -> sourceFailure(SourceError.UNAVAILABLE, status,
        "Sağlayıcı bu cihazın bağlantısını reddetti (403). Hesabınız başka bir cihazda açık olabilir ya da sağlayıcı bu uygulamaya izin vermiyor.")
    404 -> sourceFailure(SourceError.ADDRESS, status)
    429 -> sourceFailure(SourceError.UNAVAILABLE, status,
        "Sağlayıcı çok fazla bağlantı aldı (429). Biraz sonra tekrar deneyin.")
    503 -> sourceFailure(SourceError.UNAVAILABLE, status,
        "Sağlayıcı şu an yanıt vermiyor (503), biraz sonra tekrar deneyin.")
    else -> sourceFailure(SourceError.UNAVAILABLE, status)
}
