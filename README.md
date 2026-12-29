# Squares

Java okenni hra pro dva hrace inspirovana hrou ctverecky.

Aktualni verze: **4.7.1**.

## Testovaci nasazeni na dev01

[Postup sestaveni, nasazeni a obnovy](deploy/dev01/README.md) pouziva samostatny
Compose za existujicim Traefikem. Korenovy Compose zustava jen pro lokalni vyvoj.
Balicky pro server a Windows vzniknou prikazem `./deploy/dev01/package.sh` po
`mvn clean verify`. Spoustec `start-dev01.bat` oddeluje data testovaciho profilu
pomoci vlastnosti `squares.dataDir`.

## Aktualizace na 4.7.1

**Vývojová meziverze R4B.3 není určena k nasazení.**
Při přechodu z verze 4.6.1, 4.6.2 nebo 4.7.0 se schéma místní SQLite nemění.
Na serveru zavádí Flyway V4 historii blokací v PostgreSQL a V5 přechody
stavu účtu. Expiraci kontroluje server v dávkách a při osobních operacích
s výjimkou čistě čtecího ověření instalace. V6 přidává evidenci podání bez bodů.
U nového podání server porovná čas dokončení hry s blokacemi odesílatele.
V7 zavádí revize a audit změn oprávnění instalace. V8 umožňuje správci
instalaci během blokace odvolat, ale ne nově povolit.
Viz [správa účtů](deploy/dev01/README.md#místní-správa-účtů-přes-ssh)
a [správa instalací](deploy/dev01/README.md#správa-instalací-ve-v8).
Před upgradem je nutná ověřená párová záloha a odstavení starých zápisů.
Podrobnosti uvádí [postup přechodu a obnovy](deploy/dev01/README.md#historie-blokací-v4).

Pri prechodu z verze 4.6.0 nebo starsi nejprve aktualizujte server.
Pri prvnim spusteni klient automaticky prevede SQLite databazi na schema 4. Pred aktualizaci ukoncete hru a zalohujte adresar
s databazi `squares.db`, protoze starsi klient nove schema neotevre.
Oba hraci v LAN musi mit stejny build.

## Kontroly odeslaných výsledků ve verzi 4.7.1

V dialogu online účtu jsou zvlášť počty přenosů a podrobnosti o výsledcích.
Čekající síťová hra se může započítat i před potvrzením soupeře. Klient kontroluje
stav po 5 minutách v první hodině, po 30 minutách do 24 hodin a dále po 6 hodinách.
Po 7 × 24 hodinách od prvního přijetí serverem automatické kontroly skončí.
Tlačítko **Synchronizovat** ověří až 25 čekajících výsledků včetně starších her.
Dalším stiskem se přednostně kontrolují nejdéle neověřené hry.

Krátký odklad odeslání se opakuje automaticky. Při větší odchylce hodin
zkontrolujte datum a čas zařízení a zvolte **Synchronizovat**.
Nezapočtené hry zůstávají v místní historii.

## Pozastavení synchronizace ve verzi 4.7.1

Při odmítnutí osobního požadavku s HTTP 403 zůstávají hry, místní statistiky
a historie v počítači. Rozpracované podání se vrátí do RETRY. Dávka skončí,
další čekající položky a už odeslané výsledky se nemění. Veřejný žebříček
zůstává dostupný i při odmítnutí osobního umístění.

- Při blokaci zůstává přihlášení aktivní. Klient znovu zkontroluje přístup
  za pět minut nebo při ruční kontrole v dialogu online účtu.
- Po oznámení odstranění účtu se klient odhlásí. Pokud vymazání uloženého
  přihlášení selže, klient zobrazí varování a při příštím použití se pokusí
  relaci odstranit před prvním osobním požadavkem.
- Uložené odvolání zastaví registraci, podání i kontroly soupeře pro dvojici
  hráče a instalace. Platí i po odhlášení, změně propojení profilu a restartu.
  Samotné povolení správcem tento zákaz v klientovi neruší. Klient nemění
  ID instalace. Jiný účet na téže instalaci ani jiná instalace stejného hráče
  zákaz nepřebírají. Neznámá instalace a jiné odpovědi 403 čekají na další
  výslovnou kontrolu nebo nový start klienta.
- Při změně přihlášení se výsledky nepřevádějí na jiného hráče. Nové hry
  bez propojeného hráče zůstávají místní i po pozdějším propojení profilu.

Při odmítnutí před zjištěním ID hráče se zastaví daný pokus. Při dalším
ručním pokusu nebo po restartu klient znovu ověří účet přes `/me`, profil
a registraci, než začne přenášet výsledky. Starší příznak
`sync.revoked.current-session.X` s hodnotou `1` neurčuje původní relaci.
Po ověření aktivního hráče bez konkrétního zákazu jej klient odstraní
bez převodu na hráče. Při přerušení úklidu zkusí totéž při další kontrole.
Konkrétní klíče `sync.revoked.P.X` zůstanou zachované. Neznámé hodnoty
klient nepřepisuje a při chybě čtení synchronizaci nespustí.

Když místní databáze odvolání neuloží, dialog účtu zobrazí odvolání
i chybu zápisu. Dokud klient běží, pamatuje si dvojici i přes změnu
přihlášení. Po opravě úložiště lze zopakovat kontrolu v dialogu.
Opakování zápisu samo neodesílá hry ani neuvolní frontu. Uložení přihlášení
a zápis do SQLite jsou oddělené operace. Po ukončení klienta bez uloženého
zákazu rozhoduje nové ověření účtu a registrace. Pokud server mezitím
instalaci povolil, může se přenos obnovit bez dalšího potvrzení uživatele.

### Výslovné ověření po povolení instalace správcem

Při odvolání otevři dialog online účtu. Tlačítkem „Kopírovat ID instalace“
zkopíruješ pouze ID instalace. Pokud schránka není dostupná, označ a zkopíruj
ID ručně. Předej ho správci a požádej o povolení přístupu. Potom zvol
„Ověřit a pokračovat“, zkontroluj obě ID a potvrď. Výchozí volba „Zrušit“
nic neodesílá. Po potvrzení můžeš okno zavřít. Kontrola a případný přenos
čekajících výsledků doběhnou na pozadí. Okno otevřené během této práce
oznámí pouze její konec. Aktuální stav zjistíš dalším otevřením účtu.
Pokud server i po obnově přihlášení vrátí 401 a místní relace trvá,
můžeš se znovu přihlásit nebo se odhlásit. Tím se přístup neobnoví. Při neúspěšném ověření je potřeba
nové potvrzení. Přihlášení, časovač ani běžný pokus o synchronizaci
ověřovací GET nevolají. Ověření nemění oprávnění na serveru.

1. `OnlineAccountService.recoveryContext()` vrátí pro známé odvolání hráče
   a instalace neměnný kontext i bez veřejného profilu, jinak `null`.
   Samotné získání kontextu nic neodesílá. Při zrušení jej stačí zahodit.
2. Teprve po potvrzení uživatelem zavolá klient mimo vlákno UI
   `verifyRecovery(context)`. Neuložený zákaz se musí nejprve uložit.
   Jen čerstvá odpověď 200 JSON s přesně odpovídajícími ID a stavem
   ALLOWED ve stejné relaci dovolí odstranit konkrétní příznak v SQLite.
   Chyba včetně obecné 404 nebo odmítnutí metody starším serverem
   nepovolí přenos. Při dalším pokusu je nutné nové potvrzení.
3. Pouze při `RecoveryResult.RESTORED` zavolá klient jednou
   `GameResultSyncService.continueRecovery(context)` se stejným objektem.
   Do té doby nelze tento krok nahradit obecným opakováním. Změna relace
   nebo nové omezení pokračování zneplatní. Běžný tok znovu zkontroluje
   účet, profil a registraci. Ověření samo neodesílá hry ani nezaručuje
   jejich přijetí. Dočasné chyby přenosu se řídí pravidly běžné fronty.

Při chybě odstranění příznaku drží klient zákaz i v paměti. Při nejasném
výsledku COMMIT může být po ukončení procesu na disku už jen nový stav.
Bez dochovaného příznaku platí výše uvedená hranice obnovy po restartu.

### Další pravidla synchronizace

Starší server může při kontrole účtu vrátit HTTP 200 a stav BLOCKED nebo
DELETED. Klient v tom případě postupuje stejně jako při odpovídajícím
odmítnutí přístupu. Jen platná odpověď se stavem ACTIVE umožní pokračovat
k profilu a registraci. Při chybějícím či nečitelném stavu zůstává přihlášení
uložené. Po změně účtu se ruší časovače předchozí relace. Dočasnou chybu
registrace nového účtu klient zkusí napravit automaticky, poprvé za minutu.

Schéma SQLite zůstává ve verzi 4. Klient v app_settings uchovává u každé
nové hry hráče a sedadla propojená při uložení. První převzetí zafixuje
jednu dvojici pro opakovaná podání. U starších dat bez záznamu vlastníka
lze použít jen současnou vazbu vzniklou nejpozději při dokončení hry.
Při pozdějším propojení zůstane taková položka v databázi bez odeslání.
Původní vazby ani přesný čas ze starých dat nelze vždy spolehlivě obnovit.
Pokud se starší výsledek už mohl odesílat a v úvahu připadají dvě sedadla,
klient jej ponechá v historii i ve frontě a upozorní na něj v dialogu účtu.
Platí to i pro dvě sedadla stejného hráče. Klient takový výsledek neodesílá
ani nezjišťuje jeho stav na serveru. Při odpojení profilu si uloží příznak
review, aby druhé sedadlo nepřevzalo výsledek. Ruční přidělení není dostupné.
Ostatní hry se synchronizují dál. Klient automaticky neobnovuje položky DEAD.

Server 4.7.0 nemá historii blokací a podle ní hry neposuzuje. Samotné
HTTP 403 neříká, kdy hra skončila ani zda se započítá. Starý zapisující
server nesmí běžet nad schématem V6 ani novějším.

Klient 4.7.0 při 403 před výběrem hry žádnou položku nepřevezme. Při 403
během PUT výsledku však může položku označit jako `DEAD`. Hra zůstane
v místní historii, ale běžná synchronizace ji znovu neodešle.

## Diagnostika od verze 4.6.2

Klient zapisuje diagnostiku do `%LOCALAPPDATA%\Squares\logs` ve Windows
nebo do `~/.squares/logs` pri chybejicim `LOCALAPPDATA`. Nejnovejsi soubor
je `squares-0.log`. Pri dosazeni 1 MiB se log otoci, uchovavaji se tri soubory.
Pokud nelze adresar otevrit, klient muze pokracovat bez logu.

Cas je v UTC. Zaznam `START` obsahuje verzi. `DATABASE_OPEN`, `DATABASE_SAVE`
a `SYNC_STORAGE` oznacuji chybu lokalniho uloziste. `SYNC_DECODE` oznacuje
necitelny vysledek, `SUBMISSION_REJECTED` trvale odmitnute podani.
U udalosti `ACCOUNT` a `SYNC_REQUEST` je uvedena kategorie chyby a pripadny
HTTP status. Zpravy vyjimek, odpovedi serveru, prihlasovaci udaje ani obsah
her se do diagnostickych souboru nezapisuji.

## Funkce verze 4.7.0

- uchovani verze jadra u novych vysledku i po aktualizaci klienta
- automaticke opakovani po docasnem vypadku a kontrola cekajicich LAN vysledku po davkach

- idempotentni odesilani lokalnich, CPU a LAN vysledku pres `PUT /api/v1/me/game-submissions/{gameId}`
- serverova kontrola identity odesilatele, instalace a vsech domenovych invariantu vysledku
- sparovani shodnych podani obou stran LAN hry jako `PEER_CONFIRMED` a zachyceni konfliktu
- lokalni outbox se stavy pending, sending, retry, sent a dead vcetne obnovy prerusene synchronizace
- automaticka synchronizace po dokonceni hry a rucni opakovani z dialogu online uctu
- zobrazeni poctu cekajicich, odesilanych, odeslanych a chybnych vysledku
- verejny globalni casual zebricek podle celkoveho skore s kurzorovym strankovanim
- vlastni globalni umisteni prihlaseneho hrace a asynchronni karty statistik bez blokovani herniho okna
- ceske a anglicke textove katalogy s volbou jazyka v menu `Hra / Jazyk`
- jednotny jazyk klienta, prihlaseni a serverovych chyb pomoci `Accept-Language`
- SQLite schema 4 uchovava stav podani vraceny serverem a exponencialni odklad opakovani

- centralni serverova Player Identity oddelena od uctu a Squares profilu jako zaklad pro budouci vice her
- znovupouzitelna identita vyclenena do ctyr Maven modulu bez zavislosti na Swingu a hernim modelu Squares
- trvale nahodne `installationId`, ktere se vytvori jednou v lokalni SQLite databazi
- idempotentni registrace a aktualizace instalace pres `PUT /api/v1/me/installations/{installationId}`
- dobrovolne propojeni aktualniho lokalniho profilu s online Player Identity a bezpecne odpojeni
- ochrana proti prepsani vazby lokalniho profilu jinym online uctem
- zobrazeni lokalniho profilu, Player ID, Installation ID a stavu propojeni v dialogu online uctu

- lokalni uzivatelske profily s vyberem, prejmenovanim a archivaci
- obrazovka statistik dostupna pres `Hra / Statistiky` ve vsech hernich rezimech
- mistni zebricek aktivnich i archivovanych lokalnich profilu s poctem her, vyhrami, remizami, prohrami, celkovym skore a uspesnosti vyher
- SQLite historie dokoncene hry a transakcni outbox pro serverovou synchronizaci
- prihlaseni online uctu pres systemovy prohlizec pomoci OIDC Authorization Code + PKCE
- bezpecne ulozeni obnovovaci relace pomoci Windows DPAPI, automaticka obnova tokenu a odhlaseni
- nacteni online uctu a vytvoreni nebo uprava verejneho profilu primo z menu hry
- platformne nezavisle herni jadro oddelene od Swingu jako zaklad budouci Android verze
- strukturovane vysledky her se shodnym ID na obou pocitacich v sitove hre
- hra clovek vs. CPU se tremi urovnemi obtiznosti a strategii nad retezci ctvercu
- promenliva doba premysleni CPU podle slozitosti pozice bez blokovani okna, zapocitana do limitu tahu
- hra clovek vs. clovek na jednom PC
- sitova hra v rezimu server/klient
- prehledny uvodni dialog s volbami rezimu hry pod sebou
- automaticky sitovy port 1080
- automaticky vyber jedineho vhodneho sitoveho adapteru
- filtrovani virtualnich sitovych adapteru pri hostovani
- zmena sitoveho adapteru a portu v nastaveni hostitelske hry
- volitelna velikost pole 5x5 az 10x10
- nastavitelna obtiznost CPU: lehka, stredni a tezka s minimaxovym dohledem
- skore, celkovy cas hry a cas premysleni kazdeho hrace
- volitelny casovy limit tahu s prohrou padem na cas
- nastaveni hry pred startem a z menu
- hostitel urcuje nastaveni sitove hry, klient ho automaticky prevezme
- nahodne pocatecni hrany bez okamzitych hotovych ctvercu
- vestaveny chat pro sitovou hru vcetne emotikonu a zvuku prichozi zpravy
- prehledne sitove info v samostatnych radcich
- restart hry vcetne potvrzeni druhe strany v sitove hre
- volitelne zvuky
- kontrola stejneho buildu pri pripojeni klienta
- distribuce aktualniho JARu uzivatelum pres GitHub Releases
- startovaci skript overuje verzi i SHA-256 stazeneho JARu

## Spusteni

Pro testery:

```bat
start.bat
```

Pro lokalni spusteni ze zdrojoveho projektu:

```bat
run.bat
```

## Sestaveni

Desktop, herni jadro a klientské identity moduly jsou kompatibilni s Java 8.
Serverove moduly vyzaduji Java 21;
pro sestaveni celeho Maven reactoru je proto potreba JDK 21.

```powershell
mvn package
```

Verzi vsech modulu urcuje vlastnost `revision` v korenovem `pom.xml`.
Maven pri zpracovani zdroju vytvori v desktopovem JARu `squares-version.txt`.
Z nej cte verzi napoveda, LAN protokol, registrace instalace i nove vysledky.
V IDE spustte pred prvnim startem `mvn -pl squares-desktop -am process-resources`.
Verze pravidel hry a verze API zustavaji nezavisle.

Vysledny samostatne spustitelny soubor je `target\squares.jar` a obsahuje i SQLite ovladac.
Samostatne herni jadro lze sestavit a otestovat prikazem `mvn -pl squares-core package`;
jeho JAR vznikne v `squares-core\target`.
Licencni texty pouzitych knihoven jsou ulozene v `squares-desktop\src\main\resources\META-INF\licenses`
a pri sestaveni se automaticky vlozi do JARu.
Lokalni data se ve Windows ukladaji do `%LOCALAPPDATA%\Squares\squares.db`.
SQLite uchovava take jedno trvale `installationId` a dobrovolnou vazbu lokalniho
profilu na serverove `playerId`; lokalni profil zustava plne pouzitelny offline.
OIDC tokeny nejsou soucasti SQLite databaze. Desktop je uklada do souboru
`%LOCALAPPDATA%\Squares\oidc-session.dat`, zasifrovane pomoci Windows DPAPI a
navazane na prihlaseny Windows ucet.

## Struktura zdrojovych kodu

Projekt je rozdelen do sedmi Maven modulu:

- `squares-core` - platformne nezavisle modely, herni pravidla, snapshoty, vysledky a CPU strategie
- `identity-model` - Java 8 hodnotove typy identity bez zavislosti na UI nebo Springu
- `identity-client` - OIDC token lifecycle, obnoveni relace a autentizovany HTTP transport
- `identity-desktop` - Windows DPAPI, systemovy prohlizec a loopback Authorization Code + PKCE
- `identity-server` - ucty, OIDC identity, centralni Player Identity, instalace a Spring Security/JDBC
- `squares-desktop` - Windows/Swing UI, Squares REST mapovani, SQLite persistence a sitova vrstva
- `squares-server` - Squares profil, herni API a serverova synchronizace

Sdilena identita pouziva neutralni jmenny prostor `cz.humblej.identity`.
Herni kod pouziva `cz.humblej.squares` a uvnitr modulu je dale rozdelen podle odpovednosti:

- `app` - spusteni a koordinace aplikace
- `model` - profily a vysledky her
- `game` - platformne nezavisle herni jadro, stav hry a strategie pocitace
- `ui` - herni panel, dialogy, zpravy a zvuky
- `network` - sitova hra
- `codec` - serializace vysledku
- `persistence` - SQLite databaze a uloziste

Rozsahlejsi casti jsou dale rozdelene na male spolupracujici komponenty. Herni
panel pouziva samostatny renderer, kodek stavu, spravce tahu pocitace, geometrii
hran a generator nahodneho rozehrani. Aplikacni vrstva oddeluje dialog nastaveni,
praci se sitovymi adresami a spravu okna. Sitova vrstva oddeluje dratovy protokol,
klientskou relaci a bezpecne predavani prace na Swing vlakno.

## Serverove API

Navrh identity, synchronizace vysledku a globalnich zebricku je popsany v
[`docs/server-api-v1.md`](docs/server-api-v1.md). Strojove citelny kontrakt pro
budouci Windows, Android a serverovou implementaci je v
[`docs/openapi/squares-api-v1.yaml`](docs/openapi/squares-api-v1.yaml).

API v1 pocita s externim OpenID Connect prihlasenim, dobrovolnym propojenim
lokalniho profilu a serveroveho hrace a idempotentnim odesilanim vysledku z
offline outboxu. Klientem oznamene hry se nezapocitavaji do ranked zebricku;
ten bude vyzadovat budouci serverem overovane partie.

### Lokalni spusteni serveru

Server vyžaduje neprázdné databázové heslo. Kořenový Compose předává
`SQUARES_DATABASE_PASSWORD` explicitně. Pro ruční start z IntelliJ spusťte
`SquaresServerApplication` s JDK 21. Nastavte tuto proměnnou jen pro proces
IDE nebo v neveřejné lokální Run Configuration, ideálně ze správce hesel.
Nesdílejte konfiguraci v projektu, neukládejte heslo do Gitu ani do argumentů JVM.
URL a uživatele lze předat přes `SQUARES_DATABASE_URL` a `SQUARES_DATABASE_USERNAME`.

V dev01 zůstává povinný import `SPRING_CONFIG_IMPORT=configtree:/run/secrets/`.
Soubor `spring.datasource.password` ze secretu `api_db` má při tomto importu
přednost před lokální proměnnou použitou v application.yaml. Stačí samotný soubor.
Přímé nastavení Spring vlastnosti z vyššího zdroje (například
`SPRING_DATASOURCE_PASSWORD`) ji může přepsat. Nekombinujte zbytečně zdroje.
Chybějící nebo prázdné výsledné heslo včetně samotných bílých znaků zastaví
start před připojením. Chyba přihlášení k PostgreSQL je samostatný problém.

Bez autentizace jsou povolené jen GET a HEAD na `/api/v1/meta`,
`/api/v1/leaderboards/casual` a `/actuator/health`. Health vrací jen stav.
Sondy liveness a readiness vyžadují přihlášení, info není webově vystaveno.
Healthcheck kontejneru používá loopback, ale službu mohou oslovit také sousedé
v kontejnerové síti. Traefik v dev01 pro API směruje pouze `/api/v1/`.

Server, PostgreSQL a lokalni OIDC provider Keycloak lze spustit pres Docker
Compose:

```powershell
docker compose up --build -d
```

Po nabehnuti je metadata endpoint dostupny na
`http://localhost:8080/api/v1/meta` a health check na
`http://localhost:8080/actuator/health`. Flyway migrace se aplikuji automaticky
pri startu serveru. Keycloak bezi na `http://localhost:9090`; jeho lokalni
administrace pouziva `admin` / `squares-admin`.

Zivy Authorization Code + PKCE test otevre systemovy prohlizec, prijme
loopback callback a zavola `GET /api/v1/me`:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\test-local-oidc-login.ps1
```

Predpripraveny uzivatel je `tester` s heslem `squares-test`. Realm, testovaci
uzivatel, admin heslo i klient `squares-smoke` jsou urcene vyhradne pro lokalni
vyvoj a nesmi se pouzit v produkci.

Heslo se zadava pouze na strance Keycloaku v systemovem prohlizeci. Desktopova
aplikace ani Squares API heslo neobdrzi. Po uspesnem prihlaseni prohlizec vrati
jednorazovy autorizacni kod na nahodny loopback port `127.0.0.1`; desktop jej
vymeni pomoci PKCE za access a refresh token. Squares API nasledne odvozuje ucet
ze stabilni dvojice OIDC `issuer` + `subject`.

Autentizovane endpointy overuji bearer JWT proti OIDC provideru. Konfigurace se
predava promennymi `SQUARES_OIDC_ISSUER`, `SQUARES_OIDC_AUDIENCE` a
`SQUARES_OIDC_JWK_SET_URI`. Vyvojove vychozi hodnoty pocitaji s realm
`squares` dostupnym na `http://localhost:9090`. Kontejner API pouziva pro
stazeni podpisovych klicu interni adresu Keycloaku, ale issuer tokenu zustava
verejna loopback adresa. Produkcni hodnoty musi smerovat na duveryhodny HTTPS
issuer.

Desktop klient nabizi prihlaseni v `Hra / Online ucet`. Ve vychozim lokalnim
prostredi pouziva stejny Keycloak a API jako Docker Compose. Adresy lze zmenit
systemovymi vlastnostmi `squares.oidc.issuer`, `squares.api.base-uri` a
`squares.oidc.client-id`, nebo promennymi prostredi
`SQUARES_DESKTOP_OIDC_ISSUER`, `SQUARES_DESKTOP_API_BASE_URI` a
`SQUARES_DESKTOP_OIDC_CLIENT_ID`. Produkcni OIDC a API adresy musi pouzivat
HTTPS; HTTP je povoleno pouze pro `localhost` a `127.0.0.1`.

### Zrušení čekání na přihlášení

Po otevření prohlížeče můžete čekání ve hře ukončit tlačítkem Zrušit,
klávesou Esc nebo zavřením dialogu (také Alt+F4). Kartu pak zavřete ručně.
Zavření samotné karty hra nerozpozná a bez odpovědi čeká až tři minuty.
Zrušení místního čekání neodhlásí účet v prohlížeči ani neukončí SSO.
Stará karta může později ohlásit chybu spojení. Po přijetí platné odpovědi
již přihlášení nelze zrušit. Zavření okna při potvrzené obnově synchronizace
nadále ponechá přenos běžet.

### Rucni overeni online uctu ve hre

1. Spustit lokalni infrastrukturu a overit jeji stav:

   ```powershell
   docker compose up --build -d
   docker compose ps
   Invoke-RestMethod http://localhost:8080/actuator/health
   ```

   Health endpoint musi vratit stav `UP`.

2. Spustit aktualni klient ze zdrojoveho projektu pomoci `run.bat`, zvolit
   herni rezim a otevrit `Hra / Online ucet`.
3. Kliknout na `Prihlasit` a v Keycloaku pouzit `tester` / `squares-test`.
4. Po navratu do hry nastavit verejne `Uzivatelske jmeno` a `Zobrazovane
   jmeno`. Uzivatelske jmeno je globalne jedinecne, ma 3 az 24 znaku a pouziva
   pouze mala pismena bez diakritiky, cisla, `_` a `-`. Zobrazovane jmeno muze
   obsahovat Unicode a nemusi byt jedinecne.
5. Tlacitkem `Propojit profil` navazat aktualni lokalni profil na zobrazene
   Player ID. Po prihlaseni jineho uctu musi dialog odmitnout prepsani vazby,
   dokud uzivatel puvodni vazbu vedome neodpoji.
6. Dialog znovu otevrit a overit nacteni profilu pres `GET /api/v1/me` a obnovu
   instalace pres `PUT /api/v1/me/installations/{installationId}`.
7. Hru ukoncit a znovu spustit. Relace se musi obnovit bez noveho zadani hesla
   a Installation ID se nesmi zmenit.
8. Tlacitkem `Odhlasit` se refresh token revokuje a lokalni zasifrovana relace
   odstrani.

Lokalni herni profil a online Player Identity zustavaji dve rozdilne identity,
ale v dialogu je lze dobrovolne propojit. Lokalni profil zustava pouzitelny bez
internetu. Existujici vazbu nelze prepsat po prihlaseni jineho online uctu;
uzivatel ji musi nejprve vedome odpojit.

### Prihlaseni na dev01

Registrace je pouze e-mailem a heslem. Keycloak overuje e-mailovou adresu
a zajistuje obnovu hesla pres samostatny SMTP ucet Brevo pro Squares.
Desktop pouziva OIDC Authorization Code + PKCE pres systemovy prohlizec.
Testovaci ucet z lokalniho prostredi se na dev01 neimportuje.

Serverove integracni testy pouzivaji docasny PostgreSQL pres Testcontainers a
vyzaduji spusteny Docker:

```powershell
mvn -pl squares-server -am test
```

## Licence

Puvodni kod Squares je proprietarni software. Je dovoleno stahnout, nainstalovat
a spustit nezmeneny JAR pro osobni nekomercni pouziti. Prevzeti zdrojoveho kodu,
jeho upravy, odvozena dila a dalsi distribuce nejsou bez predchoziho pisemneho
svoleni autora dovoleny. Uplne podminky jsou v souboru `LICENSE.txt`.

Knihovny tretich stran zustavaji pod vlastnimi open-source licencemi uvedenymi
v `THIRD-PARTY-NOTICES.txt`.

## Publikace release

Release se publikuje na GitHub pomoci GitHub CLI:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\publish-github-release.ps1
```

Skript sestavi `dist\squares.jar`, vytvori nebo aktualizuje release podle verze ulozene v sestavenem JARu a nahraje `squares.jar`, `start.bat` a interni `squares-launcher.ps1`.
Pred nahranim overi pritomnost i obsah vsech povinnych licencnich souboru v JARu.
