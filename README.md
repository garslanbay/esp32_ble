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
- Simülasyon ekranı: BLE cihazı olmadan sahte ölçüm göndererek alarm ve canlı ekran akışını test etme (simülasyon verileri veritabanına kaydedilmez, son girilen değerler hatırlanır)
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
| `SettingsActivity.kt` | Kullanıcı tanımlı alarm eşiği ayarı |
| `SimulationActivity.kt` | BLE cihazı olmadan sahte ölçüm gönderen test/simülasyon ekranı |
| `AppPrefs.kt` | SharedPreferences tabanlı kullanıcı ayarları (alarm eşiği, simülasyon değerleri, tablo limiti) |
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


Kısa cevap: **Evet, gerçek cihazdan gelen veriler aynen okunmaya devam ediyor; simülasyon yalnızca sen butona bastığında (veya otomatik modu başlattığında) çalışıyor.** Kod üzerinden teyit ettim, iki ayrı yol birbirini bozmuyor:

## 1) Gerçek cihaz verisi hâlâ okunuyor mu? — Evet
- `BleService.startBleScan()` / `onScanResult` tarama ve ayrıştırma kodu **hiç değişmedi**; simülasyonda da servis her `onStartCommand`'da `startBleScan()` + `startWatchdog()` çağırdığı için tarama kesintisiz sürer.
- Gerçek paket geldiğinde: `manufacturerData 0x0059`/`0xFFFF` ayrıştırma → `handleSample(temp, parsedBatteryPct, parsedBatteryMv, simulated = false)` (`BleService.kt:551`).
- Yani gerçek veri için geçerli olan her şey aynı: eşik kontrolü (kullanıcı tanımlı `alarmThreshold`), `ALARM_RESET_HYST` histerezisi, 60 sn'de bir `SAVE_INTERVAL` DB kaydı, 5 sn `UI_UPDATE_INTERVAL` canlı pil/meta güncellemesi, RSSI. Tek fark `simulated = true` dalında: DB kaydı beklemeden yapılır ve UI anında yenilenir.
- Simülasyon servisi "simülasyon moduna" almıyor; sadece ek bir örnek işliyor. Aynı anda hem gerçek paket hem simülasyon örneği gelebilir, ikisi de işlenir (son gelen canlı UI'da görünür).

## 2) Simülasyon sadece simülasyon sayfasında mı aktif? — Evet
- Simülasyon verisi servise **yalnızca `ACTION_SIMULATE` intent'iyle** gidiyor; bu intent'i sadece `SimulationActivity.sendSample()` üretiyor (`SimulationActivity.kt:145`). Uygulama açılışında, ana ekranda veya servisin kendi akışında simülasyon üreten hiçbir kod yok.
- Otomatik mod (`autoRunnable`, `postDelayed`) sadece **"OTOMATİK SİMÜLASYONU BAŞLAT"** butonuna basınca `handler.post` ediliyor (`:101`) ve sayfadan çıkınca `onStop()` → `stopAutoSimulation()` ve `onDestroy()` → `removeCallbacks` ile duruyor (`:122`, `:138`). Sayfa kapanınca artık sahte veri gitmez.
- Sayfada butona basmadan hiçbir şey gönderilmez; "DEĞERİ GÖNDER / ALARM TESTİ / NORMAL DEĞER" tek seferlik gönderimdir.

## Bilmen gereken küçük yan etkiler
- **Aynı veritabanı tablosu:** Simülasyon kayıtları gerçek ölçümlerden ayırt edilemez (tabloda `sim` bayrağı yok), grafik/tablo/CSV'de gerçek veri gibi görünür. Gerçek geçmişi kirletmemek için simülasyon sayfasındaki **"Veritabanına kaydet"** onay kutusunu kapatabilirsin (kapalıyken canlı ekran/pil/meta yine güncellenir, alarm yine test edilir).
- **Zamanlayıcı paylaşımı:** Simülasyon gönderimi `lastUiUpdate`'i sıfırlar (gerçek paketin UI yenilemesi en fazla 5 sn gecikebilir) ve "kaydet" açıkken `lastSaveTime`'ı günceller (gerçek paketin DB kaydı en fazla 60 sn ötelenebilir). Alarm için böyle bir gecikme yok.
- **Alarm ortak:** Simülasyonda eşik+2 °C gönderirsen alarm gerçek veride olduğu gibi tetiklenir; gerçek cihaz eşik üstü gönderirse o da tetikler. Erteleme (snooze) kilidi ikisi için ortaktır; simülasyondaki "ALARMI SUSTUR / SIFIRLA" bu kilidi kaldırır.
- **Simülasyon da izinlere bağlı:** Servis `connectedDevice` foreground servisi olduğu için BLE izinleri (`BLUETOOTH_SCAN/CONNECT`, API 33+ `POST_NOTIFICATIONS`) verilmiş olmalı; izin yoksa `startForegroundService` çağrısı `SecurityException` ile başarısız olabilir.

Bu turda hiçbir dosyayı değiştirmedim (sadece doğrulama amaçlı `grep` çalıştırdım). İstersen simülasyon kayıtlarına ayırt edici bir işaret ekleyebilirim: örn. `SensorData`'ya `isSimulated: Boolean = false` kolonu (Room `version 3 → 4` migration'ı + tabloda `(S)` etiketi/CSV'de ayrı kolon). Onay verirsen onu da yaparım.