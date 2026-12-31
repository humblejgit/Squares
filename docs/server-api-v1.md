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

PUT /api/v1/me/profile přijímá v handle pouze 3 až 24 znaků ASCII.
První znak musí být A–Z, a–z nebo 0–9, další smějí být také `_` a `-`.
Server ověřuje celý původní řetězec bez ořezu a poté převádí písmena
na malá nezávisle na locale. Mango a MANGO se uloží a vrátí jako mango.
Založení vrací 201, změna i opakování 200. Pouhá změna velikosti písmen
vlastního jména nezvyšuje revizi. Změna displayName ji zvýší.
DisplayName se může opakovat. Handle není místní profil ani přihlašovací
jméno poskytovatele identity. Desktopový dialog dnes vstup předem ořízne a převede na malá písmena.
OnlineAccountService přijímá pouze takto zapsanou malou ASCII abecedu.
Server může ověřovat pouze skutečně doručenou hodnotu.

Neplatná syntaxe vrací 400 validation-failed. Obsazené jméno, přesná shoda
s veřejným aliasem a trvalá rezervace mají shodnou odpověď 409
handle-unavailable. Samotný prefix anon- je povolen. Běžné přejmenování
staré jméno nerezervuje. Pokud kontrola rezervací není spolehlivě dostupná,
nové přidělení i přejmenování vrátí 503 handle-check-unavailable bez
informace o konkrétním jménu. Klient má požadavek zopakovat později.
Čtení a úprava displayName při nezměněném handle zůstávají dostupné.
Pravidla 401 a 403 se nemění. Neexistuje veřejné rozhraní pro rezervace.
Odstraňování účtů zůstává vypnuté.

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

V dialogu účtu lze zkopírovat ID instalace. Samotné ID neprokazuje totožnost. Server ověřuje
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

### Žebříček a sdílené umístění

Pro GET a HEAD na `/api/v1/leaderboards/casual` a `/api/v1/me/leaderboards/casual`
platí stejné vyjednávání. Bez Accept, s `*/*` nebo s `application/json` zůstává
původní JSON. Pouze explicitní `Accept: application/vnd.squares.leaderboard-ranges+json`
nabídne meze. Vyšší q má přednost, q=0 typ zakazuje. Při shodě dvou
konkrétních typů vítězí původní JSON, explicitní rozšíření má při rovnosti
přednost před zástupným typem. Nedostupná volba vrací 406. Úspěšná odpověď
má příslušný Content-Type a Vary obsahující Accept. HEAD nepřenáší tělo.

Příklad původní odpovědi vlastníka (stejný objekt je prvkem entries)

```json
{
  "rank": 2,
  "player": {
    "playerId": "b7219a66-031a-4697-80e7-5e1b45ba882a",
    "handle": "dana",
    "displayName": "Dana",
    "revision": 1,
    "createdAt": "2026-01-01T00:00:00Z"
  },
  "statistics": {
    "games": 3,
    "wins": 2,
    "draws": 0,
    "losses": 1,
    "totalScore": 24,
    "winPercentage": 66.66666666666667
  }
}
```

Rozšířený formát téhož výsledku

```json
{
  "rank": 2,
  "player": {
    "playerId": "b7219a66-031a-4697-80e7-5e1b45ba882a",
    "handle": "dana",
    "displayName": "Dana",
    "revision": 1,
    "createdAt": "2026-01-01T00:00:00Z"
  },
  "statistics": {
    "games": 3,
    "wins": 2,
    "draws": 0,
    "losses": 1,
    "totalScore": 24,
    "winPercentage": 66.66666666666667
  },
  "rankFrom": 1,
  "rankTo": 3
}
```

Stránka má v obou případech board, rankingMetric, entries, generatedAt a při
pokračování nextCursor. Parametr limit je 1 až 100, výchozí 50. Klient
předává nezměněný kurzor se stejným Accept. Nesmí jej přenést mezi formáty
(400 invalid-leaderboard-cursor). Kurzory pokračují za posledním vráceným
řádkem. Při změně dat mohou hráče opakovat nebo vynechat. Server zatím
nerozpozná změnu generace. Po přejmenování nebo obnovení dat zahoďte také
zásobník předchozích kurzorů a načtěte první stránku.

V rozšíření platí `1 ≤ rankFrom ≤ rank ≤ rankTo` (int64). Celkové body,
výhry a počet her sestupně určují společné umístění nad celým žebříčkem.
Veřejný handle a UUID rozhodují pouze o pořadí řádků. Pro vlastní výsledek
se použije ověřená identita, bez výsledku 404. Instalace REVOKE toto čtení
neomezuje. BLOCKED a DELETED mají na osobní cestě přednostní 403.
Oba formáty používají veřejný alias. DELETED s výsledkem bez aliasu dočasně
zastaví celý žebříček včetně osobních výsledků (503 application/problem+json,
kód `leaderboard-unavailable`). Bez započtené položky výdej neblokuje.
Při 503 skrýt stará data, nezkoušet druhý formát jako náhradu.

Budoucí desktop musí ověřit Content-Type, číst všechny tři hodnoty jako long
a vykreslit rozsah až v UI (CZ „1.–3.“ nebo „4.“, EN „1–3“ nebo „4“).
Zvýraznění používá veřejné ID aktivního hráče. Z jedné stránky ani ze starého
rank nelze odvodit meze. Při návratu ke starému serveru začít nový průchod
v původním formátu a zobrazit jen pořadové číslo. Viz [OpenAPI](openapi/squares-api-v1.yaml).

### 4.1 Stav účtu na serveru 4.7.1

Každá osobní operace pod `/api/v1/me` včetně HEAD ověřuje aktuální
`accounts.status` pro ověřené `iss` a `sub`. Předchozí GET /me není nutný.
Pouze ACTIVE umožní pokračovat. BLOCKED vrací 403 s kódem `account-blocked`,
DELETED vrací 403 s kódem `account-deleted`. Neznámý stav nebo ztráta
rozpoznaného řádku znamená obecné 403 `forbidden`. Odpovědi používají
`application/problem+json`, výchozí češtinu a angličtinu podle Accept-Language.
HEAD vrací stejný stav bez těla. Veřejný žebříček zobrazuje dosavadní výsledky pouze při úplné veřejné identitě všech bodujících hráčů.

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

**Obnova synchronizace v desktopu 4.7.1.** Správce odvolá přístup
dvojice účtu a instalace na serveru pomocí `revoke-installation` (`REVOKE`).
Po 403 `installation-revoked` se známým hráčem klient uloží v SQLite zákaz pro
jeho `playerId` a `installationId`. Uložený zákaz přežije odhlášení i restart.
Jiný hráč na stejné instalaci ani jiná instalace téhož hráče jej nepřebírají.
Povolení přes `allow-installation` (`ALLOW`) ani nové přihlášení uložený příznak
neodstraní. Obnova starší zálohy může ztratit novější odvolání. Kontrola
shody obnovených dat zůstává samostatným úkolem (RESTORE-01).

1. Po povolení správcem uživatel zvolí „Ověřit a pokračovat“ a potvrdí obě ID.
   Výchozí „Zrušit“ nic neodesílá. Běžná synchronizace ani časovač tento GET
   nevolají. Případný neuložený zákaz musí klient před GET úspěšně uložit.
2. GET pouze čte. Klient vyžaduje ve stejné relaci HTTP 200, `application/json`,
   přesně tři uvedená pole, stav `ALLOWED` a shodu obou UUID. Při změně relace
   nestačí ani návrat ke stejnému hráči. Chyba sítě, neplatná odpověď ani
   odmítnutí přístup neobnoví. Jen 404 s kódem `installation-not-registered`
   znamená neznámou registraci. Ani tehdy ověření registraci nezaloží.
3. Teprve po úspěšném odstranění příznaku dané dvojice v SQLite může klient
   jednou navázat běžnou synchronizací. Znovu ověří účet, profil a registraci
   a vybere splatné položky. Změna relace nebo nové omezení může pokračování
   zastavit. Úspěch ověření nezaručuje odeslání ani přijetí všech výsledků.

Při chybě zápisu klient drží zákaz v paměti i přes odhlášení. Po restartu
nelze bez dochovaného příznaku zaručit místní pauzu. Pokud už server přístup
povolil, běžná kontrola a registrace mohou přenos obnovit bez dalšího potvrzení.
Po neúspěšném ověření je pro další GET potřeba nové potvrzení.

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
nezamyká. Výsledek posouzení vrací podle oddílu 5.2.

Při 403 během předběžné kontroly účtu, profilu či registrace se hra ještě
nevybírá. Při 403 během PUT hry vrátí klient 4.7.1 převzatou položku do
`RETRY` a zastaví dávku. Další hry zůstanou nedotčené. Klient 4.7.0 může
v tomto druhém případě označit položku `DEAD` a pokračovat další hrou.
Místní historie zůstane zachovaná, běžný přenos položky `DEAD` se neopakuje.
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
  Chyby ani veřejné odpovědi hlavičku neobsahují. GET nevyžaduje instalaci
  a bez vlastního podání vrací 404.
- Klient 4.7.1 čte hlavičku u PUT i GET. Chybějící, víceznačnou nebo neznámou
  hodnotu bere jako `UNKNOWN_LEGACY`. Jinak platné potvrzení přijme, ale
  způsobilost z něj neodvozuje a dříve uložené rozhodnutí nepřepíše.
  Klient 4.7.0 čte jen tělo odpovědi.
- `ELIGIBLE` znamená běžné podání, nikoli příslib bodů. Body vyžadují profil a hru
  bez konfliktu. I pozdější založení profilu může zpřístupnit původní výsledek.
- `INELIGIBLE` znamená konečné vlastní potvrzení `ACCEPTED` i u NETWORK,
  `UNVERIFIED`, `ranked=false`, `updatedAt=receivedAt`. Bez bodů, obsazení sedadla,
  párování nebo vlivu na soupeře. Klient už nečeká na soupeře. Samotné
  `ACCEPTED` neznamená, že se hra započítá.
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

**HTTP 429 při PUT hry.** Klient 4.7.1 uloží položku do `RETRY`.
Podle kódu rozhodne, zda v témže průchodu může vybrat další hru.

| Kód | Další výběr v dávce | Další pokus o tuto hru |
|---|---|---|
| `submission-deferred` | Pokračuje | Časovač respektuje jedinou hodnotu `Retry-After` v celých sekundách 1 až 300. Při chybějící, opakované či neplatné hodnotě použije vlastní exponenciální odklad od minuty do hodiny. Ani ruční pokus uložený termín nepředběhne. |
| `submission-clock-skew` | Pokračuje | Pro tuto hru se časovač nenastaví. Zkontrolujte hodiny zařízení a zvolte „Synchronizovat“. |
| Jiná nebo nerozpoznaná 429 | Průchod končí | Klient nepoužije `Retry-After`. Použije vlastní exponenciální odklad, ručně lze zkusit přenos dříve. |

V jednom průchodu se stejná položka nevybere dvakrát. Po dokončení dávky
klient plánuje nejbližší další pokus nebo kontrolu soupeře.
U GET se časové kódy pro PUT neuplatní.
Klient 4.7.0 při každé 429 během PUT použije vlastní odklad a ukončí průchod.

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
pouze ručně. Limit 25 her na průchod platí pro kontroly přes GET. Automaticky
klient vybírá splatné hry, ručně přednostně nejdéle nekontrolované včetně her po lhůtě.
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
- `403` - odepřený přístup k účtu nebo instalaci. U PUT hry také chybějící registrace.
- `404` - zdroj neexistuje nebo k nemu uzivatel nema pristup.
- `406` - pro žebříček nebyl přijat žádný podporovaný formát.
- `409` - obsazeny handle nebo konflikt idempotentniho podani.
- `422` - JSON odpovida schematu, ale porusuje herni invariant.
- `429` - omezeni frekvence nebo budouci cas hry podle oddilu 5.2.

- `503` - žebříček je dočasně nedostupný při chybějícím aliasu.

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
