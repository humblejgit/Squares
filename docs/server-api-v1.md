# Squares server API v1 a serverove identity

Stav: identita uctu, Player Identity, verejny profil a registrace instalace implementovany

Tento dokument urcuje hranici mezi Windows klientem, budoucim Android klientem
a serverem. Stavajici lokalni profily zustavaji plne funkcni bez internetu.
Napojeni lokalniho profilu na serverovy ucet je dobrovolne.

Strojove citelny kontrakt je v
[`docs/openapi/squares-api-v1.yaml`](openapi/squares-api-v1.yaml).

## 1. Hlavni rozhodnuti

1. API pouziva HTTPS, JSON a zakladni cestu `/api/v1`.
2. Squares server neuklada hesla. Prihlaseni zajistuje OpenID Connect provider.
3. Windows i Android pouziji Authorization Code flow s PKCE v externim
   systemovem prohlizeci. Windows pouzije loopback redirect, Android overeny
   app-link redirect.
4. Trvalou prihlasovaci identitou je dvojice OIDC `issuer` + `subject` (`iss` +
   `sub`). E-mail, zobrazovane jmeno ani handle nejsou identita.
5. Jeden ucet ma ve verzi v1 prave jednu verejnou hracskou identitu.
6. Lokalni `PlayerProfile.id` se nikdy nepovazuje za globalni identitu.
7. Klientem odeslane vysledky mohou tvorit pouze nezavazny casual zebricek.
   Hodnoceny ranked zebricek prijima jen hry, jejichz tahy a vysledek overil
   server.
8. Odeslani vysledku je idempotentni pres
   `PUT /me/game-submissions/{gameId}`. Opakovani stejneho pozadavku je bezpecne;
   jiny obsah pro stejneho hrace a `gameId` vrati `409 Conflict`.
9. Chyby pouzivaji `application/problem+json` podle RFC 9457.
10. Casove udaje jsou UTC timestampy ve formatu RFC 3339.

Relevantni standardy:

- OAuth pro nativni aplikace: https://www.rfc-editor.org/rfc/rfc8252.html
- Aktualni OAuth security BCP: https://www.rfc-editor.org/rfc/rfc9700.html
- OpenID Connect Core: https://openid.net/specs/openid-connect-core-1_0.html
- HTTP Problem Details: https://www.rfc-editor.org/rfc/rfc9457.html
- HTTP idempotence: https://www.rfc-editor.org/rfc/rfc9110.html#name-idempotent-methods
- OpenAPI 3.1.1: https://spec.openapis.org/oas/v3.1.1.html

## 2. Identity

### 2.1 Urovne identity

| Identita | Vlastnik | Viditelnost | Ucel |
| --- | --- | --- | --- |
| `account_id` | server | soukroma | ucet, blokace, audit, vlastnictvi dat |
| OIDC `issuer` + `subject` | identity provider | soukroma | stabilni vazba prihlaseni na ucet |
| `player_id` | server | verejna | centralni Player Identity napric hrami |
| `local_profile_id` | klient | pouze zarizeni | stavajici offline profil v SQLite |
| `installation_id` | klient | ucet a server | rozliseni instalace a diagnostika; nikdy autentizace |

`account_id` a `player_id` jsou serverem generovana UUID. `player_id` vznikne pri
prvnim autentizovanem pozadavku nezavisle na Squares profilu. Je proto centralni
Player Identity, na kterou mohou budouci hry navazat vlastni verejne profily,
aniz by herni API odhalovalo interni identitu uctu.

### 2.2 Verejny profil

Verejny hrac ma:

- `playerId`: nemenne UUID,
- `handle`: globalne unikatni ASCII jmeno o delce 3 az 24 znaku,
- `displayName`: zobrazovane Unicode jmeno o delce 1 az 40 znaku,
- `createdAt` a `revision`.

Handle se normalizuje na mala pismena pomoci locale-independent pravidel a
server rezervuje nevhodna nebo systemova jmena. `displayName` neni identita a
nemusi byt unikatni.

### 2.3 Vznik a prihlaseni uctu

1. Klient otevre systemovy prohlizec a provede OIDC Authorization Code + PKCE.
2. Klient posle access token jako `Authorization: Bearer ...`.
3. Server overi podpis, `iss`, `aud`, `exp` a typ tokenu.
4. Server vyhleda `account_id` podle unikatni dvojice (`issuer`, `subject`).
5. Pri prvnim platnem tokenu server vytvori ucet bez verejneho profilu.
6. `GET /me` vrati stav uctu a centralni `playerId`.
7. `GET /me/profile` vrati `404`, dokud Squares profil neexistuje.
8. Klient vytvori profil pres `PUT /me/profile` a zaregistruje instalaci.

Pristupove a obnovovaci tokeny se neukladaji do databaze `squares.db` v
otevrenem tvaru. Android pouzije zabezpecene uloziste vazane na Keystore;
Windows uloziste vazane na uzivatelsky ucet systemu.

### 2.4 Vazba na lokalni profil

Lokalni databaze pozdeji dostane samostatnou tabulku vazeb, nikoli zmenu
vyznamu stavajiciho `profiles.id`:

```text
profile_server_links
  local_profile_id  -> profiles.id
  server_player_id
  installation_id
  linked_at
```

Jeden lokalni profil muze byt propojen nejvyse s jednim serverovym hracem.
Jeden serverovy hrac muze byt prihlasen na vice instalacich. Na sdilenem Windows
pocitaci ma kazdy propojeny lokalni profil vlastni prihlasovaci relaci.

## 3. Instalace

Klient pri prvnim startu vygeneruje nahodne `installation_id` a po prihlaseni ho
zaregistruje pomoci `PUT /me/installations/{installationId}`. Posila pouze:

- platformu `WINDOWS` nebo `ANDROID`,
- verzi aplikace,
- verzi `squares-core`,
- locale a cas posledniho kontaktu.

Kopírování ID instalace z dialogu je plánované. Samo o sobě neprokazuje totožnost. Server ověřuje
access token a aktuální stav účtu. Odvolání se vztahuje jen na dvojici účtu
a instalace. Neodhlašuje uživatele a nemění ostatní instalace ani účty.

| Stav dvojice po ověření účtu | PUT registrace | PUT hry včetně opakování |
|---|---|---|
| Neznámá | 201, nová registrace | 403 `installation-not-registered` bez registrace |
| Aktivní | 200, aktualizace metadat | Běžné zpracování včetně 201, 200 a 409 |
| Odvolaná | 403 `installation-revoked` bez změny řádku | 403 `installation-revoked` bez změny výsledků |

Běžná registrace nikdy neruší odvolání. GET vlastního podání nevyžaduje
instalaci. Stejný hráč může zopakovat totožné podání z jiné aktivní instalace.
Původní vazba i čas přijetí zůstávají zachovány. Odvolání samo o sobě nemění
historickou způsobilost hry. Po povolení se na nové podání uplatní běžná
pravidla včetně blokace účtu v době dokončení. API v1 nenabízí operaci
odvolání ani povolení instalace.

## 4. API v1

### Verejne operace

- `GET /meta` - verze API, aktualni verze pravidel a minimalni verze klienta.
- `GET /players/{playerId}` - verejny profil.
- `GET /players/{playerId}/statistics` - casual a ranked statistiky.
- `GET /leaderboards/casual` - verejny casual zebricek podle celkoveho skore,
  kurzorove strankovani.

### Autentizovane operace

- `GET /me` - stav uctu a centralni Player Identity bez herne specifickych dat.
- `GET /me/profile` - vlastni Squares profil, nebo `404`, pokud jeste neexistuje.
- `PUT /me/profile` - idempotentni vytvoreni nebo uplna aktualizace profilu.
- `GET /me/installations/{installationId}` - pouze ověření vlastní registrace.
- `PUT /me/installations/{installationId}` - registrace nebo aktualizace aktivní instalace.
- `PUT /me/game-submissions/{gameId}` - idempotentni odeslani vysledku.
- `GET /me/game-submissions/{gameId}` - stav synchronizace vysledku.
- `GET /me/leaderboards/casual` - vlastni pozice a casual statistiky
  prihlaseneho hrace; hrac bez zapocitaneho vysledku dostane `404`.

API neprijima `account_id` od klienta. Vlastnika vzdy odvozuje z access tokenu.

### 4.1 Stav účtu na serveru 4.7.1

Každá osobní operace pod `/api/v1/me` včetně HEAD ověřuje aktuální
`accounts.status` pro ověřené `iss` a `sub`. Předchozí GET /me není nutný.
Pouze ACTIVE umožní pokračovat. BLOCKED vrací 403 s kódem `account-blocked`,
DELETED vrací 403 s kódem `account-deleted`. Neznámý stav nebo ztráta
rozpoznaného řádku znamená obecné 403 `forbidden`. Odpovědi používají
`application/problem+json`, výchozí češtinu a angličtinu podle Accept-Language.
HEAD vrací stejný stav bez těla. Veřejný žebříček zobrazuje dosavadní výsledky.

Nejprve se ověřuje JWT. Chybějící přihlášení vrací 401 `unauthorized`,
neplatný bearer 401 s výzvou Bearer a prázdným tělem. Při platném JWT
může MVC odmítnout vadné UUID, chybějící hlavičku, nečitelný JSON nebo
neplatná pole ještě před kontrolou účtu. Kontrola účtu předchází hledání
osobního zdroje, kontrole instalace, kolizím profilu a porovnání podání.

#### Ověření vlastní instalace (GET a odpovídající HEAD)

`GET /api/v1/me/installations/{installationId}` vyžaduje bearer JWT a úplné
hexadecimální UUID X ve tvaru 8-4-4-4-12 (i velká písmena). Po autentizaci
vrací chybný formát 400 `validation-failed`. Účet A určí výhradně přesné
`iss` a `sub`. Jeden SELECT v transakci pouze pro čtení ověří v tomto pořadí:

1. Bez místního účtu vrátí 404 `installation-not-registered`. BLOCKED a DELETED
   mají přednost před stavem instalace i její absencí. U ACTIVE znamená
   otevřená blokace nebo skutečné odblokování v budoucnosti 403 `forbidden`.
2. Chybějící A/X i samotná existence cizí B/X vrátí stejnou 404 jako chybějící účet.
   Nenulové `revoked_at` vlastní dvojice vrátí 403 `installation-revoked`.
3. Povolená A/X bez jednoznačné vazby v `player_identities` vrátí 403 `forbidden`.
   Veřejný profil není nutný. Úspěch je 200 `application/json` přesně se třemi poli.

```json
{"playerId":"11111111-1111-4111-8111-111111111111","installationId":"22222222-2222-4222-8222-222222222222","status":"ALLOWED"}
```

Úspěch i chyby používají `Cache-Control: no-store`. Staré 200 se neobnovuje přes 304.
Chyba DB je chyba serveru. GET nezakládá účet, hráče ani registraci, neaktualizuje
poslední kontakt ani audit a neukončuje blokaci. I po plánovaném konci vrací
BLOCKED 403 `account-blocked`, dokud jiná operace nebo plánovač nepotvrdí ACTIVE.
Během změny může čtení vidět předchozí potvrzený stav. Nový dotaz po COMMIT
vidí změnu. Výsledek nezaručuje přijetí hry. Oba PUT vše znovu ověří pod zámky.

**Plánovaný desktop.** Teprve výslovná volba „Ověřit a pokračovat“ po povolení
správcem umožní ověření. Obnovení synchronizace vyžaduje ve stejné ověřené relaci
200, přesný tvar odpovědi, ALLOWED, shodu obou ID s místním hráčem a instalací
a úspěšné místní uložení. Při nesouladu, 401/403/404, jiné odpovědi, výpadku
či chybě uložení zůstane synchronizace zastavená. Rozhoduje HTTP stav spolu
s kódem. Obecná 404 od proxy ani odmítnutí metody starším serverem neprokazují
chybějící registraci. Bez automatického PUT, přenosu výsledků či změny ID.
SESSION-01, STORE-01, obnova fronty, obě tlačítka včetně „Kopírovat ID instalace“,
lokalizace dialogu i vizuální testy jsou plánované. Ztrátu novějšího odvolání
obnovou starého snímku řeší samostatně RESTORE-01.

#### Ostatní osobní operace

První transakce zajišťuje existenci účtu a vazby OIDC. Až po jejím ukončení
začne transakce osobní operace. Obě mohou postupně použít stejné připojení.
Druhá transakce načte účet pomocí SELECT FOR UPDATE, pod zámkem vyhodnotí
konec blokace a rozhodne o přístupu před případným vznikem hráče. Zámek drží
do konce operace. Registrace a podání poté zamknou existující řádek instalace
pomocí SELECT FOR UPDATE a zkontrolují odvolání. U podání následuje zámek hry.
První registraci dosud chybějící dvojice chrání zámek účtu a složený primární klíč.
Osobní čtení stejného účtu se proto mohou navzájem zdržet.

Jakmile uplyne plánovaný konec platné blokace, požadavek může pokračovat
bez čekání na pravidelnou dávku. Po expiraci vytvoří server bod návratu.
Při následné chybě osobní operace vrátí změny od tohoto bodu včetně případně
založeného hráče, potvrdí expiraci a předá původní chybu obsluze API.
Při selhání celé transakce se konec znovu vyhodnotí při další kontrole.
DELETED se automaticky neobnovuje. Při rozporu stavu s otevřeným intervalem
nebo při skutečném odblokování zaznamenaném v budoucnosti vrátí server
HTTP 403 bez úprav historie. To platí i po uplynutí plánovaného konce.
Pozdější zpracování expirace se skutečným časem nejvýše rovným času
rozhodnutí je přípustné.

Po odblokování posuzuje server nové podání podle historie vlastního účtu.
Pod zámkem hry nejdřív hledá stejného vlastníka v obou evidencích. Teprve
u nového výsledku načte čas PostgreSQL přes `clock_timestamp()`. Účet soupeře
nezamyká. Výsledek posouzení vrací podle oddílu 5.2. Desktop zatím novou
hlavičku nevyhodnocuje.
Klient 4.7.0 může po 403 při odesílání označit položku DEAD.
Meziverze není určena k nasazení.

## 5. Odeslani hry a duveryhodnost

### 5.1 Kategorie

| Typ hry | Overeni | Casual | Ranked |
| --- | --- | --- | --- |
| lokalni dva hraci | `UNVERIFIED` | ano | ne |
| hrac proti CPU | `UNVERIFIED` | ano, stejny zebricek | ne |
| soucasna LAN hra, jedna strana | `UNVERIFIED` | ano, ihned pro dolozeneho hrace s profilem | ne |
| soucasna LAN hra, shodne obe strany | `PEER_CONFIRMED` | ano | ne |
| budouci serverova online hra | `SERVER_VERIFIED` | ano | ano |

`PEER_CONFIRMED` znamena jen to, ze oba klienti poslali stejny vysledek. Neni to
dukaz, ze klienti nebyli upraveni.

### 5.2 Pravidla prijeti

- URL `gameId` musi byt UUID a je globalnim ID hry z `GameResult.gameId`.
- Server znovu overi vsechny invarianty, ktere dnes overuje `GameResult`.
- Sedadla musi byt prave `RED` a `BLUE`.
- Skore, outcomes, duvod konce a CPU konfigurace musi byt konzistentni.
- `submittedBySeat` musi oznacovat prihlaseneho hrace. Server nepripise hru
  jinemu `playerId` pouze podle tela pozadavku.
- U LAN hry `PENDING_PEER` ceka na potvrzeni, body mohou pribyt ihned. Shodu urcuje
  kanonicka herni data bez serverovych metadat a bez `coreVersion`.
- Rozpor dvou zpusobilych podani stejne LAN hry vede na `CONFLICTED` a odebrani prispevku.
- `LOCAL`, `COMPUTER` a soucasny `NETWORK` vstup nikdy nevytvori ranked vysledek.
- Uspesny vlastni PUT (201 pri vytvoreni, 200 pri opakovani) i GET (200)
  vraci jedinou hlavicku `X-Squares-Score-Eligibility`. JSON ma stale pole
  `gameId`, `submissionStatus`, `verificationStatus`, `ranked`, `receivedAt` a `updatedAt`.
  Chyby ani verejne odpovedi hlavicku neobsahuji. Chybejici nebo neznamou hodnotu
  nelze povazovat za rozhodnuti. GET nevyzaduje instalaci a bez vlastniho podani vraci 404.
- `ELIGIBLE` znamena bezne podani vcetne starsich her. Body vyzaduji profil a hru
  bez konfliktu. I pozdejsi zalozeni profilu muze zpristupnit puvodni vysledek.
- `INELIGIBLE` znamena konecne vlastni potvrzeni `ACCEPTED` i u NETWORK,
  `UNVERIFIED`, `ranked=false`, `updatedAt=receivedAt`. Bez bodu, obsazeni sedadla,
  parovani nebo vlivu na soupere. Samotne ACCEPTED nevypovida o zpusobilosti.
- Po kontrole aktualniho pristupu, instalace a platnosti PUT ma vlastni opakovani
  prednost pred novym posouzenim. Aktualni blokace ci smazani brani i GET (403).
  U nove hry rozhoduje pouze `finishedAt` odesilatele v UTC oriznute dolu na mikrosekundy
  a jeho efektivni blokace [zacatek, drivejsi z planovaneho a skutecneho konce).
  LEGACY zacina hranici evidence. Starsi offline hry nemaji limit stari.
  Server nemuze overit skutecny fyzicky okamzik offline hry.
- Budouci dokonceni se neuklada. Do peti minut vcetne vraci PUT 429
  `submission-deferred` a `Retry-After` v sekundach zaokrouhlenych nahoru (nejmene 1).
  Nad pet minut vraci 429 `submission-clock-skew` bez harmonogramu, overte hodiny zarizeni.
  Po dosazeni casu lze podani zopakovat. Od limitu proxy rozlisujte tyto chyby podle kodu.
  Desktop 4.7.0 a dosavadni 4.7.1 pri 429 pouziji vlastni RETRY a ukonci aktualni pruchod.

### 5.3 Idempotence a outbox

Soucasny lokalni outbox muze pouzit `aggregate_id` jako `{gameId}` v URL. Stavovy
automat klienta:

```text
PENDING -> SENDING -> SENT
              |         ^
              +-> RETRY-+
              +-> DEAD (trvala 4xx chyba)
```

Opakovany `PUT` vrati existujici vysledek i pri zmene samotne `coreVersion`.
Bezne podani uchovava puvodni JSON a hash. Pri rozdilu hashu porovna JSONB
bez vrchniho `coreVersion`. Nezapocitane podani uchovava jen otisky a metadata.
Semanticky otisk SHA-256 vychazi z hodnot DTO v poradi deklarace bez `coreVersion`,
vcetne poctu hracu a jejich puvodniho poradi, sedadla, ID a plne presnosti Instant.
Pole jsou UTF-8 s 32bitovou delkou v bajtech (big endian, -1 pro null), enumy pouzivaji
name(), cas Instant.toString(), UUID standardni zapis, cisla desitkovy zapis a boolean true/false.
Chybejici volitelne pole odpovida null po nacteni DTO. Verze pravidel `rulesVersion` se stale
kontroluje. Jiny obsah pro stejne
`gameId` a prihlaseneho hrace vrati `409` s problem code
`submission-payload-conflict`.

Klient od verze 4.6.1 uklada `coreVersion` pri zapisu vysledku do outboxu. Pro stare
zaznamy bez teto hodnoty ulozi verzi pri prvnim prevzeti z fronty. Pri aktivni
relaci po docasnem vypadku naplanuje dalsi pokus s exponencialnim odkladem
od jedne minuty do jedne hodiny. Desktop 4.7.1 kontroluje `PENDING_PEER`
podle stari od prvniho serveroveho `receivedAt`. V prvni hodine po 5 minutach,
od jedne hodiny po 30 minutach a od 24 hodin po 6 hodinach. Od 168 hodin
pouze rucne. Kazdy pruchod overi nejvyse 25 her. Automaticky vybere splatne
hry, rucne prednostne nejdele nekontrolovane vcetne her po lhute.
Prave odeslanou hru ve stejnem pruchodu znovu nedotazuje.

## 6. Navrh serverove databaze

Backend ma pouzit PostgreSQL. Minimalni tabulky:

### `accounts`

- `account_id uuid primary key`
- `status` (`ACTIVE`, `BLOCKED`, `DELETED`)
- `created_at`, `updated_at`

### `account_identities`

- `issuer text`
- `subject text`
- `account_id uuid references accounts`
- primary key (`issuer`, `subject`)

Jeden ucet muze byt v budoucnu propojen s vice identity providery, ale propojeni
vyzaduje znovuovereni obou identit.

### `player_identities`

- `player_id uuid primary key`
- `account_id uuid unique references accounts`
- `created_at`, `updated_at`

### `players` (Squares profil)

- `player_id uuid primary key references player_identities`
- `handle`, `normalized_handle unique`
- `display_name`
- `revision`, `created_at`, `updated_at`

### `installations`

- `account_id uuid references accounts`
- `installation_id uuid`
- `platform`, `app_version`, `core_version`, `locale`
- `created_at`, `last_seen_at`, `revoked_at`
- primary key (`account_id`, `installation_id`)

### `game_submissions`

- `submission_id uuid primary key`
- `game_id uuid`
- `submitted_by_player_id uuid references player_identities`
- `installation_id uuid`
- `payload jsonb`, `payload_hash bytea`
- `status`, `received_at`, `updated_at`
- unique (`game_id`, `submitted_by_player_id`)

### `unscored_game_submissions`

V6 uklada vlastni rozhodnuti podle dvojice hry a hrace, ucet, instalaci, sedadlo,
priznak NETWORK, cas dokonceni a prvniho prijeti a oba otisky. Bez JSON a vazby na hru.
Pri nesouladu vlastnika nebo dvojim rozhodnuti server vraci 500 `submission-unavailable`.

### `games` a `game_players`

Normalizovana autoritativni projekce prijatych podani. Uchovava take snapshot
jmen, aby pozdejsi prejmenovani nezmenilo historii. `games` obsahuje
`verification_status` a `ranked`; tyto hodnoty vypocita pouze server.

### Zebricek

Zebricek je odvozena projekce, ne zdroj pravdy. Verze v1 zachova metriku
celkoveho skore pro casual board. Ranked rating a sezony se doplni az se
serverove rizenou online hrou.

## 7. Chyby a HTTP semantika

- `400` - syntakticky nebo obecne neplatny pozadavek.
- `401` - chybejici/neplatny access token.
- `403` - ucet nema opravneni, je blokovan nebo byl odstranen.
- `404` - zdroj neexistuje nebo k nemu uzivatel nema pristup.
- `409` - obsazeny handle nebo konflikt idempotentniho podani.
- `422` - JSON odpovida schematu, ale porusuje herni invariant.
- `429` - omezeni frekvence nebo budouci cas hry podle oddilu 5.2.

Problem Details obsahuje stabilni strojovy `code`; klient nesmi rozhodovat podle
lokalizovaneho `detail`.

## 8. Bezpecnostni pravidla

- Pouze TLS; zadne tokeny v URL nebo logu.
- OIDC discovery a povoleny issuer/audience jsou explicitni serverova
  konfigurace.
- JWT algoritmus se bere z povolene konfigurace, ne slepe z hlavicky tokenu.
- `email`, `preferred_username` a `displayName` se nepouzivaji jako klic uctu.
- Refresh tokeny rotovat, pokud to provider podporuje.
- Rate limit oddelene pro IP, ucet a zapis vysledku.
- Verejne odpovedi neobsahuji e-mail, issuer, subject, installation ID ani
  account ID.
- Audit uchovava duvod zmeny verification/ranked stavu.
- Smazany ucet se ve starych hrach anonymizuje bez poruseni integrity vysledku.

## 9. Stav implementace

Ve verzi 4.7.0 jsou hotove serverove moduly, OIDC identita, registrace
instalace, idempotentni game submissions, serverova validace `GameResult`,
lokalni SQLite outbox a Windows klient vcetne retry/offline stavu.

Casual zebricek, vlastni umisteni a asynchronni zobrazeni ve Windows klientovi
jsou implementovane. Dalsim klientem nad stabilnim API muze byt Android.

Mimo rozsah v1 jsou hesla spravovana Squares serverem, WebSocket matchmaking,
serverove rizena online partie, ranked rating, sezony, moderacni UI a automaticke
propojovani uctu podle e-mailu.
