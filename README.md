# ESP32 BLE Sıcaklık Takip Uygulaması

ESP32 veya uyumlu BLE sensöründen sıcaklık ve pil bilgilerini alıp Android cihazda gösteren, geçmiş ölçümleri Room veritabanına kaydeden Kotlin uygulaması.

## Özellikler

- BLE üzerinden sensör verisi tarama
- Anlık sıcaklık, pil yüzdesi ve pil voltajını (mV) gösterme
- Ölçümleri yerel Room veritabanına kaydetme
- Sıcaklık geçmişini grafik ve pil ölçümlerini tablo olarak görüntüleme
- Sıcaklık, pil yüzdesi ve mV değerlerini CSV olarak dışa aktarma
- Ayarlar ekranından kullanıcı tanımlı alarm eşiği (varsayılan 38.0 °C, 0-85 °C arası)
- Sıcaklık eşiği aşıldığında sesli, titreşimli ve ekran alarmı
- Simülasyon ekranı: BLE cihazı olmadan sahte ölçüm göndererek alarm/kayıt/grafik akışını test etme
- Arka planda tarama için foreground service ve tarama watchdog'u

> BLE cihaz adresi `BleService.kt` içinde tanımlıdır. Alarm eşiği Ayarlar ekranından değiştirilir ve `AppPrefs` (SharedPreferences) içinde saklanır. Sensörünüz farklı bir BLE veri biçimi veya adres kullanıyorsa tarama/ayrıştırma kodunu buna göre güncelleyin.

## Teknoloji ve gereksinimler

- Kotlin ve Android Gradle Plugin
- JDK 17
- Android SDK 36
- Minimum Android sürümü: Android 7.0 (API 24)
- Android 12 ve üzeri cihazlarda BLE tarama/bağlantı izinleri; Android 13 ve üzeri cihazlarda bildirim izni

## Kaynak kod yapısı

| Dosya | Sorumluluk |
|---|---|
| `MainActivity.kt` | Ana ekran, sıcaklık grafiği, geçmiş tablosu, izinler ve CSV dışa aktarma |
| `BleService.kt` | BLE tarama, veri ayrıştırma, arka plan servisi, veritabanı kayıtları, alarm ve simülasyon örnekleri |
| `AlarmActivity.kt` | Ekran kilitliyken açılan sıcaklık alarmı |
| `SettingsActivity.kt` | Alarm eşiği ve geçmiş tablosunda gösterilecek kayıt sayısı ayarları |
| `SimulationActivity.kt` | BLE cihazı olmadan sahte ölçüm gönderen test/simülasyon ekranı |
| `AppPrefs.kt` | SharedPreferences tabanlı kullanıcı ayarları (alarm eşiği, veri limiti) |
| `SensorData.kt` | Room sensör ölçümü modeli |
| `SensorDao.kt` | Ölçüm ekleme ve geçmiş verileri sorgulama |
| `AppDatabase.kt` | Room veritabanı kurulumu |
| `app/src/main/res/` | Ekran düzenleri, tema ve uygulama kaynakları |
| `.github/workflows/Build.yml` | Debug APK oluşturma ve Actions artifact olarak yükleme |
| `.github/workflows/Release.yaml` | İmzalı release APK oluşturma ve GitHub Release'e yükleme |

## Projeyi derleme

Projeyi Android Studio'da açıp Gradle eşitlemesinden sonra **Build > Build APK(s)** seçin. Komut satırında JDK 17 ile:

```bash
./gradlew assembleDebug
```

Debug APK şu konumda oluşturulur:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Windows PowerShell'de:

```powershell
.\gradlew.bat assembleDebug
```

## GitHub Actions ile APK oluşturma

### Debug APK

GitHub deposunda **Actions > Build Android APK > Run workflow** adımlarını izleyin. İşlem tamamlanınca run sayfasındaki **Artifacts > app-debug** dosyasını indirin.

### İmzalı release APK

Release workflow'u kalıcı bir Android keystore kullanır. Değerleri yalnızca GitHub depo secrets alanına ekleyin:

**Settings > Secrets and variables > Actions > Repository secrets**

| Secret adı | İçerik |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | `.jks` keystore dosyasının Base64 kodlanmış içeriği |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore dosyasının parolası |
| `ANDROID_KEY_ALIAS` | Keystore içindeki anahtar alias'ı |
| `ANDROID_KEY_PASSWORD` | Anahtarın parolası |

Windows PowerShell'de keystore'u Base64 olarak panoya kopyalamak için:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\esp32_ble-release.jks")) | Set-Clipboard
```

Ardından **Actions > Build and Release APK > Run workflow** ile çalıştırın. Etiket alanını boş bırakırsanız otomatik oluşturulur. Başarılı işlemden sonra imzalı `app-release.apk`, GitHub Release sayfasında bulunur.

> Keystore dosyasını ve parolalarını güvenli bir yerde yedekleyin. Aynı imza anahtarı olmadan sonraki sürümler mevcut release uygulamasının üzerine güncellenemez. Keystore'u veya parolaları Git'e, issue'lara ya da sohbetlere eklemeyin.

## İzinler

Uygulama BLE tarama ve bağlantı, bildirim, titreşim ve foreground service izinlerini kullanır. İzin isteklerini Android cihazda onaylayın. Üreticiye özgü pil kısıtlamaları arka plan taramasını etkileyebilir.
