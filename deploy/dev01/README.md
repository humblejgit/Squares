# Squares na dev01

Testovací prostředí má vlastní adresář `/opt/docker/apps/squares`. Používá existující síť
`proxy`, Traefik `websecure` a resolver `letsencrypt`. Nemění nastavení hostitele ani proxy.
Kořenový `compose.yaml` v repozitáři patří výhradně lokálnímu vývoji.

| Cesta na https://squares.devandbyte.com | Účel |
|---|---|
| /api/v1/meta | Veřejná kontrola API |
| /api/v1/ | Herní API |
| /auth/realms/squares/ | OIDC, registrace, ověřování a obnova hesla |
| /auth/resources/ | Styly a skripty přihlašovací stránky |

Kořen domény nemá webovou stránku. Pro administraci, realm master, Actuator ani port 9000
neexistuje veřejná trasa. Síť `proxy` se považuje za důvěryhodnou pro předané hlavičky
v rozsahu 172.19.0.0/16. Služby připojené na tuto sdílenou síť mohou komunikovat přímo.
Databáze je jen v interní síti. API a Keycloak mají vlastní databázi, vlastníka i heslo.

## Sestavení mimo VPS

Na Linuxu s JDK 21, Mavenem 3.9, Dockerem, Pythonem 3 a unzip spusťte z kořene repozitáře

```bash
mvn clean verify
./deploy/dev01/package.sh
cd target
sha256sum -c squares-dev01-4.7.0.sha256
```

Na server přeneste pouze `squares-dev01-4.7.0.tar.gz` přes SSH uživatele admin v Tailscale.
Ověřte SHA-256 proti lokálnímu výsledku. Archiv neobsahuje konfiguraci s hesly.
Pro Windows rozbalte `squares-dev01-client-4.7.0.zip` a spusťte `start-dev01.bat`.
Klient používá samostatný profil `%LOCALAPPDATA%\\Squares-dev01` včetně SQLite, tokenů a logů.
Běžný launcher nadále používá původní konfiguraci.

## První spuštění po schválení

1. Ověřte směřování DNS, volné názvy routerů, síť `proxy` a správnou adresu odesílatele v Brevo.
   Připravte samostatný SMTP klíč Squares. Nepoužívejte údaje monitoringu.
2. Jako admin s archivem v domovském adresáři spusťte následující příkazy pouze pro novou instalaci.
   Před prvním startem upravte případně `BREVO_FROM` v `.env`. Výchozí návrh je
   `squares@devandbyte.com`. Jméno a klíč SMTP se zadávají interaktivně na VPS.

```bash
sudo install -d -o admin -g "$(id -gn)" -m 0700 /opt/docker/apps/squares
cd /opt/docker/apps/squares
tar --same-permissions -xzf "$HOME/squares-dev01-4.7.0.tar.gz"
./smtp.sh
./init.sh
docker network inspect proxy --format '{{json .IPAM.Config}}'
docker compose config -q
docker compose pull
docker compose up -d --wait --wait-timeout 420
docker compose ps
./backup.sh
./check.sh
./restore-test.sh
```

3. Ověřte z externího klienta platný certifikát, registraci, doručení ověřovacího e-mailu,
   přihlášení pomocí PKCE, odeslání hry a obnovu hesla. Formulář používá e-mail bez
   samostatného uživatelského jména, jména a příjmení. Heslo má alespoň 12 znaků.
   Veřejný herní profil se nastavuje samostatně. Ověřte, že Traefik nezpřístupňuje
   `/auth/admin/`, `/auth/realms/master/` ani `/actuator/health`.
4. Udržujte adresář `secrets` v režimu 0700. Soubory připojované jednotlivým kontejnerům
   jsou uvnitř čitelné i pro jejich různé UID. Uložte bezpečnou zálohu klíčů mimo VPS.
   Pro první správu Keycloaku použijte `/opt/keycloak/bin/kcadm.sh` uvnitř služby
   `squares-id`, adresu `http://localhost:8080/auth`, realm `master`, dočasný účet
   `bootstrap` a heslo ze `secrets/identity_admin`. Po vytvoření a ověření vlastního
   správce dočasný účet odstraňte. Nikdy nezveřejňujte administrační konzoli.
5. Import realm proběhne jen při vytvoření. Změny SMTP včetně rotace klíče vyžadují
   aktualizaci nastavení existujícího realm v Keycloaku i odpovídajících souborů
   v `secrets`. Po změně souborů znovu vytvořte kontejner. Samotná změna souborů
   nepřepíše databázi. Při ztrátě hesel je obnovte ze zálohy.

## Provoz a dohled

Limity pro PostgreSQL, Keycloak a API jsou 768, 1280 a 896 MiB, celkem 2,875 GiB.
Součet CPU limitů je 2 vCPU. Při prvním startu může Keycloak několik minut připravovat
runtime. Zkontrolujte využití paměti, CPU, místo pro zálohy a případné OOM v Netdata.

Časovače instalujte až po schválení změny systemd. Používají místní čas serveru.
Ověřte soulad s časovou zónou zálohy Restic. Žádný skript nemění její konfiguraci.

```bash
sudo install -m 0644 squares@.service squares-*.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now squares-backup.timer squares-check.timer squares-restore-test.timer
systemctl list-timers 'squares-*'
```

- V 01:45 se provedou dva samostatné konzistentní dumpy. Každý má vlastní snímek.
  Pro společný okamžik obnovy zastavte před ruční zálohou oba zapisující kontejnery.
  Až po ověření obou souborů se atomicky nahradí `backups/current.tar` a zůstane
  i `backups/previous.tar`. Obsah je citlivý včetně konfigurace SMTP a podpisových klíčů.
  Ověřte po záloze ve 03:00 přítomnost aktuálního archivu, konfigurace a potřebných
  tajemství v šifrovaném Restic snapshotu a zkontrolujte výjimky. Samotný volume nestačí.
- Každých pět minut se kontrolují tři healthchecky, veřejná metadata, OIDC issuer a stáří
  lokálního archivu s hodinovou tolerancí. Každý 15. den v měsíci v 10:00 se testuje
  obnova lokálního archivu ve zvláštním PostgreSQL bez sítě. Pro ověření vzdálené
  zálohy spusťte také `./restore-test.sh /absolutni/cesta/k/obnovenemu/current.tar`.
- Pro Healthchecks.io vytvořte samostatné kontroly podle uvedených intervalů. Do souborů
  `secrets/backup.curl`, `secrets/check.curl` a `secrets/restore-test.curl` s právy 0600
  vložte vždy jediný řádek `url = "https://hc-ping.com/UUID"` s příslušnou tajnou adresou.
  `job.sh` odešle heartbeat jen po úspěchu. Bez souborů běží jen lokální kontroly.
  Výsledky čtěte přes `journalctl -u squares@backup.service` a odpovídající jednotky.

## Aktualizace a obnova

Před změnou spusťte `./backup.sh`, archiv zkopírujte mimo pracovní adresář a uchovejte
původní balíček. Zachovejte `.env`, `secrets/`, `backups/` a volume. Při změně JARu
použijte `docker compose up -d --force-recreate --wait --wait-timeout 420`.
Při návratu ke starší aplikaci ověřte kompatibilitu migrací. Nikdy nepoužívejte
`docker compose down -v` nad daty VPS.

Při havárii nejprve ověřte důvěryhodný archiv přes `restore-test.sh`. V prázdném
náhradním prostředí obnovte soubory včetně tajemství, spusťte pouze databázi a importujte
oba dumpy. Příklad předpokládá čisté databáze vytvořené skriptem init-db.sh a spuštění
z adresáře aplikace. Původní prostředí uchovejte odděleně.

```bash
set -eu
umask 077
docker compose up -d --wait db
tmp=$(mktemp -d)
tar -xf backups/current.tar -C "$tmp" squares.dump identity_db.dump SHA256SUMS
(cd "$tmp" && sha256sum -c SHA256SUMS)
docker compose exec -T db pg_restore -U postgres -d squares --role=squares --no-owner --single-transaction --exit-on-error < "$tmp/squares.dump"
docker compose exec -T db pg_restore -U postgres -d identity_db --role=identity_app --no-owner --single-transaction --exit-on-error < "$tmp/identity_db.dump"
rm -f "$tmp/squares.dump" "$tmp/identity_db.dump" "$tmp/SHA256SUMS"
rmdir "$tmp"
```

Před přepnutím provozu ověřte účty, poslední výsledky a obnovu klíčů. Zabraňte současnému
směrování dvou instalací na stejnou adresu. Potom spusťte služby, zopakujte funkční testy
a zaznamenejte skutečné RPO a RTO. Test importu sám o sobě neověřuje obnovu celého VPS.
