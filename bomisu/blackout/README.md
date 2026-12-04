# BomisuBlackout — ASP 26.2

Skopiuj zawartość `plugins/` do katalogu `plugins/` serwera. JAR i ZIP tworzą parę: plugin wysyła prywatny marker oraz napis, a paczka zawiera shadery i modele dla zasłony. To wydanie ZIP zawiera tylko zasoby blackoutu, bez kosmetyków Bomisu.

Ustawienia do testu na tym samym komputerze (`server.properties`):

```properties
require-resource-pack=true
resource-pack=http://127.0.0.1:25573/Bomisu.zip
resource-pack-id=78a94407-a7b1-42eb-8659-738e3464e312
resource-pack-sha1=6cf099eb10a84c1b06d49f16cfd00b1c43974a49
```

Dla graczy spoza localhost udostępnij ZIP pod dostępnym dla klientów adresem i zmień `resource-pack`. Jeśli używasz już paczki serwerowej, scal zasoby i wpisy `overlays` zamiast zastępować paczkę. Przelicz SHA-1 gotowego ZIP-a.

Źródła pluginu są w `src/`. Osobne kontrole anomalii ruchu w silniku ASP włącza opcja JVM `-Dbomisu.freecamChecks=true`; shader jej nie wymaga.
