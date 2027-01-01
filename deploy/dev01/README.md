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
neexistuje veřejná trasa. Databáze je jen v interní síti.
API a Keycloak mají vlastní databázi, vlastníka i heslo.

## Důvěra v proxy a předstartovní kontroly

Správce Traefiku musí nejprve rezervovat stabilní IPv4 na síti `proxy` mimo dynamický
příděl a ověřit ji i po znovuvytvoření proxy. Současná dynamická adresa nic nezaručuje.
Zkontrolujte IPAM, skutečnou zdrojovou adresu a přepis příchozích X-Forwarded-* na hraně.
Do `.env` zapište `TRAEFIK_TRUSTED_IP` jako jedinou tuto IPv4 bez masky, portu či seznamu.
Ověřte, že nejde o adresu sítě, broadcast, bránu ani jiný kontejner. Síť zůstává sdílená,
ostatní kontejnery mohou oslovit backend přímo. Omezení určuje pouze důvěru v hlavičky.
Stack Traefiku tento balíček nemění.

Používejte Bash, Docker Compose s podporou podmínek závislostí, Python 3, OpenSSL a flock.
Spouštějte jako admin z adresáře instalace bez přepsání proměnných z prostředí shellu,
bez COMPOSE_FILE a se správným projektem `squares`. Všechny příklady níže jsou pro Bash.
`bash start.sh --check` kontroluje místní soubory a efektivní model včetně IPv4, nemění
práva, nevytváří adresáře a nepotřebuje běžící DB. Totéž platí pro --check-bootstrap
s doplňkovou konfigurací a heslem. Oba režimy vyžadují kompletní startovací soubory,
platné skripty a JSON. Na Linuxu se kontrolují přesné režimy .env (0600), secrets
(0700), připojených tajemství (0444) a čitelnost souborových mountů všemi UID.
Na Windows nelze z POSIX bitů spolehlivě ověřit ACL. Zopakujte kontrolu na Linuxu.
Přístup ovlivňují i ACL a bezpečnostní politiky hostitele. Hesla DB a bootstrapu
mají 64 malých hexadecimálních znaků bez zakončení nebo s jediným LF z 4.7.0.
Při chybě obnovte originál, neprovádějte konverzi. Kontrola neověří rezervaci IP, platnost hesel ani obsah DB.
Chybějící či prázdná IP zastaví i Compose config, backup.sh, check.sh a restore-test.sh.
Samotné config -q přijme některé chybné neprázdné hodnoty. Skript start.sh je odmítne
před výměnou služby. I přímý Compose kontroluje IP uvnitř keycloak.sh před spuštěním JVM,
ale může už nahradit kontejner. Proto při aktualizaci nepoužívejte přímé up.

Před běžným up db skript navíc ověřuje dostupnost očekávaného pgdata podle
efektivního modelu a u existujícího (i zastaveného) kontejneru db jeho skutečný
mount /var/lib/postgresql. Při chybě zkontrolujte projekt, kontext Dockeru, název
a obsah svazku. Samotná existence svazku nezaručuje správný obsah. Během kontroly
neměňte konfiguraci ani svazky. Přímé up tyto hostitelské kontroly obchází.
U souborových bind mountů Compose nesmí vytvořit chybějící cestu jako adresář.

Jednorázová služba identity-check čte přes identity_app jen katalog nebo tabulku realm.
Před první instalací požaduje prázdné schéma public, v běžném režimu existující aktivní
master i squares. Při chybě zastavte postup. Kontrola nepokrývá jiná schémata, souběžné
zásahy, oprávnění správců ani restart existujícího kontejneru mimo Compose. Nikdy nespouštějte
dva instalační postupy najednou. Neobcházejte kontrolu pomocí --no-deps. start.sh sám
spouští jednorázový run --rm, který před vynuceným vytvořením obou aplikačních kontejnerů ověří databázi. Skript čeká až 420 s
na zdraví každého z nich. Při pomalém importu zkontrolujte stav stávající instance,
neopakujte bootstrap naslepo. Automatický restart Dockeru SQL kontrolu neopakuje.
identity-check není trvale běžící služba pro Netdata.

Po přerušení nejprve ověřte stav kontejnerů a schématu. Jestliže zůstal jen
prázdný svazek nové instalace, ověřte jeho původ, prázdné schéma a kompletní původní
údaje před pokračováním --bootstrap bez dalšího --new. U rozpracovaného importu
vyčkejte na dokončení. Pokud už existují oba aktivní realmy, ověřte správce a
pokračujte běžným režimem. Při částečném schématu nebo nejistotě zastavte postup,
uchovejte stav a použijte ověřenou obnovu.

## Sestavení mimo VPS

Na Linuxu s JDK 21, Mavenem 3.9, Dockerem, Pythonem 3 a unzip spusťte z kořene repozitáře

```bash
mvn clean verify
./deploy/dev01/package.sh
cd target
sha256sum -c squares-dev01-4.7.1.sha256
```

Na server přeneste pouze `squares-dev01-4.7.1.tar.gz` přes SSH uživatele admin v Tailscale.
Ověřte SHA-256 proti lokálnímu výsledku. Archiv neobsahuje konfiguraci s hesly.
Pro Windows rozbalte `squares-dev01-client-4.7.1.zip` a spusťte `start-dev01.bat`.
Klient používá samostatný profil `%LOCALAPPDATA%\\Squares-dev01` včetně SQLite, tokenů a logů.
Běžný launcher nadále používá původní konfiguraci.

Pro opakovatelnou kontrolu z kořene repozitáře spusťte `python3 deploy/dev01/test-deployment.py`.
Používá dočasnou konfiguraci bez kontaktu s aplikací. Compose config je skutečný, negativní testy svazku
a selhání před up/run používají simulaci Docker CLI se záznamem volání.
Neprovádí nasazení ani test přihlášení.

## Soukromá správa a MFA před odebráním přístupu

Správce infrastruktury musí předem připravit oddělený privátní HTTPS vstup na témže
důvěryhodném Traefiku. Například samostatný entrypoint dostupný jen na loopbacku hostitele
za SSH tunelem přes Tailscale, s platným certifikátem pro SQUARES_HOST a s routováním
celého /auth/ na squares-id:8080 jen na tomto vstupu. Ověřte omezení firewallu i zvenku.
V odděleném profilu správní stanice nasměrujte původní jméno lokálně na 127.0.0.1
a tunelem lokální port 443 na privátní TLS vstup hostitele. Použijte původní HTTPS origin,
bez výjimky pro certifikát. Nikdy nepřidávejte správní cesty do websecure. Bez této
nebo rovnocenné ověřené cesty nepokračujte. Po práci odstraňte tunel i místní mapování.

1. V prohlížeči otevřete na tomto originu `/auth/admin/master/console/`. Přihlaste se
   fungujícím účtem. U existující instalace ověřte v master skutečnou efektivní roli
   admin, dočasné označení v konzoli a atribut is_temporary_admin. Samotné jméno
   bootstrap ani přítomnost souboru nedokazuje oprávnění či platnost hesla.
2. V master založte osobního správce s unikátním heslem ze správce hesel, přidělte
   realm roli admin a vyžádejte Configure OTP. V druhém profilu prohlížeče dokončete
   registraci TOTP, odhlaste se a v nové relaci ověřte heslo i druhý faktor, přístup
   k uživatelům a rolím master a správě squares. Samotný kcadm tento test nenahrazuje.
3. Nezávisle ověřte nouzový účet s odděleným druhým faktorem a bezpečnou úschovou
   nebo procvičenou offline obnovu. Zachovejte původní relaci do ověření obou cest.
4. Po přechodu na běžný kontejner zopakujte přihlášení i kontrolu rolí v nové relaci.
   Teprve potom ručně vyřaďte prokazatelně dočasný účet, ukončete jeho relace a znovu
   ověřte stálý přístup. Při selhání ponechte funkční účet a zastavte změny.

Pro master navrhujeme nejméně 16 znaků, vyloučení jména a známých slabých hesel,
MFA a po pěti neúspěších dočasnou prodlevu s postupným růstem do 15 minut bez trvalé
blokace. Nejdřív prověřte dopad na posledního správce a nouzový přístup. Na 14 dní
uchovávejte jen nutné události přihlášení, selhání, změn faktorů a správy rolí,
bez reprezentací požadavků, tokenů a citlivých detailů. Omezte čtenáře a ověřte výmaz
i v exportech. Změny schvaluje správce samostatně. Master ani přihlášení hráčů se
automaticky nemění.

## Nová instalace

Ověřte prázdný cílový adresář, absenci původního pgdata i starších dat a dostupnost
soukromé správy. Připravte vyhrazené SMTP údaje, DNS, certifikát a rezervaci proxy.
Po vytvoření .env doplňte adresu a zkontrolujte odesílatele. Heslo nikdy nevkládejte
do příkazů, výstupů ani .env.

```bash
sudo install -d -o admin -g "$(id -gn)" -m 0700 /opt/docker/apps/squares
cd /opt/docker/apps/squares
tar --same-permissions -xzf "$HOME/squares-dev01-4.7.1.tar.gz"
install -m 0600 env.example .env
```

Po ruční úpravě .env pokračujte jednotlivě a při první chybě zastavte.

```bash
bash smtp.sh
bash init.sh --new
docker compose -f compose.yaml -f compose.bootstrap.yaml config --quiet
bash start.sh --check-bootstrap
bash start.sh --bootstrap
```

Pouze --new vytváří čtyři náhodná hesla a odmítá existující svazek či částečnou sadu.
db_admin čte postgres entrypoint, api_db a identity_db nastavují role při prvním
spuštění init-db.sh. Změnou souboru se hesla v již existující databázi nemění.
Chraňte secrets a backups režimem 0700, hesla pro různé UID režimem 0444, .env režimem
0600. Při ztrátě obnovte originály. Uchovejte šifrovanou kopii mimo hostitele.

Pouze pro první přístup použijte bootstrap s údajem ze secrets/identity_admin přes
zabezpečený správce hesel. Proveďte kroky 1–3 výše. Potom přejděte na běžný režim.

```bash
docker compose ps -q squares-id
bash start.sh
docker compose ps -q squares-id
docker compose ps
bash backup.sh
bash restore-test.sh
bash check.sh
```

Porovnejte ID před a po změně. Ověřte v metadatech kontejneru absenci mountu
identity_admin a proměnných KC_BOOTSTRAP_ADMIN_* bez výpisu jejich hodnot. Proveďte krok 4.
Ověřte HTTPS discovery, issuer, interní JWKS, API, registraci, doručení pošty, reset
hesla, PKCE a odeslání hry. Z veřejné strany nesmí být dostupné admin, master,
Actuator ani 9000. Startup import existující realm přeskočí. Rotace SMTP vyžaduje
i změnu konfigurace realmu a nové vytvoření kontejneru.

## Historie blokací V4

**Tato meziverze není určena k nasazení.** Následující návrh přechodu vyžaduje kontrolu.
Flyway načte ze společné cesty `classpath:db/migration` verze 1 a 4 z modulu
identity-server a verze 2 a 3 ze squares-server. Původní verze zůstávají beze změny.
V4 potřebuje dostupné důvěryhodné rozšíření `btree_gist`. Ve zvoleném obrazu
PostgreSQL 18.4-alpine ho může založit vlastník databáze squares bez SUPERUSER.
Existující rozšíření se zachová. Při chybě zastavte přechod a prověřte původ
rozšíření, oprávnění a kolize objektů. Nepřidávejte globální práva.

V servisním okně před prvním startem nového serveru odstavte všechny instance
starého API, další zapisující úlohy i zápisy do identity_db. Zabraňte jejich
automatickému restartu, vyčkejte na ukončení transakcí a zaznamenejte inventář
včetně účtů podle stavu, instalací, her, podání, žebříčku a historie Flyway.
Vytvořte a ověřte společný archiv obou databází a uchovejte jej odděleně před
rotací. Nejprve ověřte přechod na izolované kopii. Pouze jeden proces smí provést
upgrade. Zámek SHARE nad accounts chrání okamžik převzetí stavů v rámci transakce
V4, sám nezabrání pozdějším zápisům staré aplikace. Před uvolněním provozu
porovnejte inventář, zkontrolujte Flyway validate, počty LEGACY a hranici evidence.

V4 uloží jediný okamžik začátku evidence v `account_block_history_start.started_at`
i na prázdné DB. Každý tehdejší BLOCKED obdrží od tohoto okamžiku jeden otevřený
interval LEGACY s původcem migration:V4. Původní datum blokace není známo.
ACTIVE ani DELETED nedostanou domnělou historii. Časy vytvoření a aktualizace
účtu o blokaci nevypovídají. Dřívější hry a skóre se nepřepočítávají.

Generovaný `account_blocks.effective_period` je rozsah timestamptz se zahrnutým
začátkem a vyloučeným koncem. Z obou známých konců rozhoduje dřívější, jediný
známý konec platí samostatně, dva NULL znamenají neomezené období. Při plánu
do 18:00 UTC a uzavření v 18:07 je 18:00 mimo blokaci, skutečný čas zůstává
18:07. Ruční uzavření v 17:40 období zkrátí. Přesnost je jedna mikrosekunda.
Databáze odmítá překryv u téhož účtu, nekonečné časové hodnoty a neúplné údaje
o uzavření. Částečný unikátní index vyžaduje uzavření předchozího řádku i po
plánovaném konci. Při odstranění účtu se historie kaskádově nemaže.

### Místní správa účtů přes SSH

Vývojová verze není připravená k nasazení. Server už posuzuje nová podání
podle času dokončení hry a historie blokací odesílatele (varianta B).
Nástroj správy účtů nepřepočítává výsledky ani pořadí.
Po samostatném schválení používejte jen důvěryhodnou instalaci v soukromém
adresáři admin (0700), přes SSH v Tailscale. Spouštěč account-admin.sh (0700)
a modul account-admin.py (0600) vlastní admin. Potřebují Bash, Python 3.9+
a existující Compose projekt se službou db a psql 18. Zkontrolujte místní
Docker kontext, projekt a .env podle pravidel výše. Nástroj nic nestartuje.

Příklady v Bash se syntetickými identifikátory. Před změnou porovnejte
account_id s výsledkem find a status. player_id označuje hráče, block_id
jedinou konkrétní blokaci. Používejte UUID ve formátu 8-4-4-4-12.

```bash
./account-admin.sh help
./account-admin.sh find Hra_42
./account-admin.sh status 11111111-1111-4111-8111-111111111111
./account-admin.sh history 11111111-1111-4111-8111-111111111111
./account-admin.sh history 11111111-1111-4111-8111-111111111111 --before 22222222-2222-4222-8222-222222222222
./account-admin.sh block 11111111-1111-4111-8111-111111111111 --duration 7d
./account-admin.sh block 11111111-1111-4111-8111-111111111111
./account-admin.sh unblock 11111111-1111-4111-8111-111111111111 22222222-2222-4222-8222-222222222222
```

- find porovná celý handle po převodu ASCII na malá písmena. Účet bez
  profilu lze zkontrolovat podle account_id. Čtení běží v READ ONLY, vždy UTC.
  EFFECTIVE je účinná blokace, EXPIRED_PENDING čeká po plánovaném konci na
  uzavření, NONE znamená bez otevřené blokace. INCONSISTENT vyžaduje šetření.
  history vypíše nejvýše 20 řádků od nejnovějšího a příkaz pro další stránku.
- Délka je kladné celé číslo bez úvodních nul a m, h nebo d (60, 3600 nebo
  86400 sekund). Maximum je 2147483647 sekund. Vynechání znamená neurčito.
  Pro block nástroj přidělí a před zápisem ukáže nové block_id.
- Zadejte deklarované jméno (1–100 znaků), důvod (1–500 znaků) a přesně
  BLOCK nebo UNBLOCK. Prázdné, čistě bílé a řídicí vstupy nejsou přípustné.
  Okolní mezery jména se odstraní. Prefixy `system:` a `migration:` jsou
  vyhrazené interním operacím bez ohledu na velikost písmen. Nástroj je odmítne
  před zápisem (kód 2). V textu důvodu jsou povolené.
  Důvod na terminálu se nezobrazuje. Při automatizovaném testu čte nástroj
  tři řádky UTF-8 ze stdin. Nepište důvod do příkazu ani prostředí. Sdílený
  účet admin neprokazuje totožnost operátora. Jméno je vlastní prohlášení.
- Při potvrzení nečeká otevřená transakce. Po něm se pod zámkem účtu porovná
  verze účtu, hráč a otevřená blokace. Při změně ověřte nový stav. Rozhodnutí
  o skutečném čase přechodu náleží funkcím V5. Při překročení plánovaného konce
  může ruční uzavření vrátit EXPIRED.
- Úspěch block potvrzuje pouze CREATED nebo UNCHANGED, úspěch unblock pouze
  UNBLOCKED nebo EXPIRED. Pro obě operace jsou přípustná odmítnutí STALE,
  MISSING, DELETED a INCONSISTENT, pro block navíc BLOCKED. ACTIVE náleží
  pouze kontrole expirace. Nepřípustná kombinace, neznámá či nečitelná
  odpověď a timeout znamenají nejistý výsledek (kód 6).
- Kódy jsou 0 dokončeno, 2 chybný vstup, 3 nenalezeno, 4 odmítnuto,
  5 zrušeno nebo EOF, 6 selhání či neznámý výsledek. Po přerušení zápisu
  neopakujte block naslepo. Ověřte status a history podle vypsaných UUID,
  případně projděte starší stránky. Nástroj neopakuje zápis.
- Nástroj používá docker compose exec -T a nesuperuživatelskou roli squares.
  Blokace účtu zapisuje přes V5, změny instalace přes funkci V8. Parametry předává přes stdin pomocí psql `\bind`.
  Při riziku standardního logování hodnot parametrů odmítne změnu. Důvody
  zůstávají dostupné v DB, zálohách a výstupu history. Chraňte terminál,
  nepřesměrovávejte historii do logů a prověřte případné auditní moduly,
  nahrávání SSH a diagnostiku. Přístup k Dockeru i vlastnictví DB poskytují
  širší práva než tento nástroj.

Po sestavení spusťte z kořene repozitáře `python3 deploy/dev01/test-deployment.py --archives`
a `python3 deploy/dev01/test-account-admin.py`. Druhý test rozbalí obě části
nástroje do dočasného adresáře a používá jedinečný izolovaný Compose projekt,
PostgreSQL 18.4 bez sítě a jen syntetická data. Před úklidem ověří identitu projektu.
Volitelným argumentem test-account-admin.py je adresář čerstvých syntetických
exportů restoreArchives (viz níže). Test z nich načte pouze tabulku historie
Flyway V9 a V10 a srovná ji s očekávanými migracemi. Bez argumentu používá
syntetickou historii. Nepředávejte provozní zálohy.

### Přechody a expirace V5

Flyway V5 patří do identity-server. Nad historií V4 přidává částečné indexy
pro naplánované konce a kontrolu skutečného odblokování podle účtu a času
a funkce s právy volajícího (SECURITY INVOKER).
Při přechodu z V3 se nejprve provede V4 včetně převzetí LEGACY. V5 nemění
dříve uložené řádky. Správa je dostupná jen místně, bez veřejné administrace.

- `block_account(account_id, block_id, actor, reason, seconds)` očekává nové UUID
  intervalu od volajícího. NULL nebo vynechání délky znamená dobu neurčitou.
  Délka je celé číslo od 1 do 2 147 483 647 sekund. Den je 86 400 sekund v UTC.
  Začátek určuje databáze. Stejná žádost o otevřený interval vrátí UNCHANGED,
  jiné parametry téhož ID nebo již uzavřené ID vrátí STALE. Jiná žádost za trvání
  blokace vrátí BLOCKED. Nový interval vzniká pouze při CREATED. Po termínu
  lze v jedné transakci uzavřít starou blokaci a zahájit novou.
- `unblock_account(account_id, block_id, actor, reason)` uzavře pouze uvedenou
  otevřenou blokaci (UNBLOCKED). Chybné nebo staré ID vrátí STALE. Po uplynutí
  termínu se zapíše EXPIRED s původcem system:expiry i při ruční kontrole.
- `expire_account(account_id)` vrací ACTIVE, BLOCKED nebo EXPIRED. Všechny
  tři cesty používají account_block_transition. Chybějící účet vrací MISSING,
  odstraněný DELETED. Nesoulad ACTIVE s otevřeným intervalem, BLOCKED bez něj
  nebo začátek či skutečné odblokování v budoucnosti znamená INCONSISTENT.
  Kontrola zahrnuje i uzavřené řádky s již uplynulým plánovaným koncem.
  Opožděné zpracování je v pořádku, pokud skutečný konec není v budoucnosti.
  Při rozporu server zamítne osobní přístup a hlášení neobsahuje identitu
  ani důvod. Rozpor musí prověřit správce.
  Neplatné parametry vyvolají SQLSTATE 22023. Důvody ani údaje o správci
  nepatří do logů. Vstupy se mají předávat vázanými parametry.

Funkce zamkne nejprve účet, poté otevřenou blokaci. Po získání zámků odečte
clock_timestamp() jednou pro celé rozhodnutí. Změny stavu, updated_at a historie
se potvrzují spolu. Osobní operace drží zámek účtu až do konce transakce.
Po expiraci umožňuje bod návratu vrátit jen následné neúspěšné změny.
Založení účtu a vazby probíhá před transakcí operace, takže ani při osmi
souběžných požadavcích nepotřebuje žádný druhé současné připojení.

Každá instance po minutě od startu a poté minutu po dokončení předchozí
kontroly vybere nejvýše 32 účtů podle termínu a UUID. Nastavení Spring
`humblej.identity.block-expiry-delay` přijímá kladnou dobu ISO 8601, výchozí
`PT1M`. Zamčené účty přeskočí pomocí FOR UPDATE OF a SKIP LOCKED. Termín
znovu ověří pod zámkem. Po chybě celé dávky následuje další pravidelný pokus.
Osobní požadavky kontrolují termín nezávisle na dostupnosti a vytížení dávky.

EXECUTE je ve V5 odebráno PUBLIC u všech čtyř funkcí. Oprávnění vlastníka
squares zůstávají. Role identity_app nemá přístup k aplikační databázi.
Staré uzavřené intervaly nástroj nemění ani nemaže.
Vlastník DB může řádky přímo změnit či odstranit a upravit ochranná omezení.
Historie proto není nezměnitelný audit. U nového podání server ověřuje
`effective_period @> finishedAt` pouze pro účet odesílatele. Podání z doby
blokace eviduje od V6 odděleně bez bodů. Platné opakování téhož podání
zachovává původní rozhodnutí.

### Ověření zálohy a návrat před V4

Skript restore-test.sh ověřuje oba soubory vůči manifestu a obnovuje je
do čistého izolovaného PostgreSQL jako squares a identity_app. Záloha musí
pocházet z důvěryhodného zdroje. Kontrolní součet sám původ nedokazuje.
Čistá obnova nepotřebuje předinstalovat rozšíření. pg_restore ho vytvoří
pod rolí squares včetně komentáře. Ponechte oddělená práva CONNECT.
Test přijme přesnou úspěšnou historii od V1 po některou z verzí V3 až V10 včetně názvů
a kontrolních součtů. Obnova ze souboru i ze stdin zachovává původní verzi
bez spuštění Flyway. Před upgradem ověřte samostatnou zálohu obou databází
pomocí restore-test.sh v izolovaném kontejneru. Upgrade vyzkoušejte zvlášť
na obnovené kopii. Zapisující server 4.7.0 nesmí běžet nad V6 ani nad žádnou novější verzí.

V6 přidává prázdnou evidenci unscored_game_submissions. Test kontroluje
strukturu, vlastnictví hráče a nepřítomnost stejné dvojice hry a hráče v obou
evidencích. Pod rolí squares ověřuje zápis bez hry, jedinečnost, omezení
otisků i nezměněný žebříček. Sondy končí ROLLBACK.

Záloha s --no-acl neobsahuje REVOKE funkcí. Před obnovou čisté databáze
squares nastavte výchozí oprávnění vlastníka podle příkladu nouzové obnovy níže.
Bez tohoto kroku by nově vytvořené funkce mohly být spustitelné pro PUBLIC.
Nastavení platí i pro další funkce vytvořené rolí squares v této databázi.
Skript je nastavuje před pg_restore. U V5 až V10 ověří podpisy, vlastníka, režim
SECURITY INVOKER, efektivní EXECUTE a nepřítomnost cizích grantů a oba indexy.
V transakci s rollbackem provede blokaci, ruční ukončení a expiraci. Po blokaci
a ručním ukončení ověří také stav účtu a čas změny, identifikátory, původce,
důvody, plán na 86 400 sekund, hranice účinnosti a zachování staršího záznamu.
Při chybě nastavení nepřipojujte aplikaci. Starší zálohy se při testu nepovyšují.

U V4 až V10 skript prověří hranici evidence, rozšíření, klíče, povinné sloupce obou
nových tabulek, generovaný rozsah, omezení a index. V PostgreSQL 18 vyžaduje
u omezení současně vynucování (`conenforced`) a dokončenou validaci
(`convalidated`). Samotné `attnotnull` může označovat i dosud nevalidované
omezení. Ani oba příznaky nepotvrzují správnost výrazu CHECK.

Ve stejné izolované obnově proto skript pod rolí squares vytvoří zkušební účet
a intervaly s náhodnými identifikátory. Porovná celé rozsahy včetně hranic [),
plánovaný, dřívější ruční i opožděný konec, uzavření bez plánu a otevřené období.
Ověří odmítnutí nesprávných časů, původu, důvodu a údajů o uzavření, překryvu
i druhého otevřeného řádku. Při úspěchu transakci ukončí ROLLBACK. Při chybě
psql ukončí spojení bez potvrzení a skript selže. Kontroly pokrývají vybrané
případy, neposkytují důkaz rovnocennosti všech možných výrazů.

Od V9 skript ověřuje databázové ochrany žádostí, aliasů a rezervací a pohled
se sdíleným pořadím. Nekontroluje aplikační výpočet MAC ani externí klíče.
U V10 před pomocnými zápisy porovná množinu ID her ve všech čtyřech zdrojích
s evidencí revizí. Kladná revize nemusí být počet podání. Shoda ID nedokládá
správnost obsahu ani původ potvrzení V6 a neopravňuje k převodu historie.
Starší zálohy V3–V7 lze ověřit, správu instalací na těchto verzích nelze použít.

Z kořene repozitáře lze s místním Dockerem a Bash spustit regresní test
`bash deploy/dev01/test-restore.sh`. Čte skutečné SQL migrace a používá
syntetickou historii s poli potřebnými pro kontrolu. Testuje kopii skutečného
skriptu přes soubor i standardní vstup. Záměrně poškozené kopie se vytvářejí
pouze v dočasném kontejneru bez sítě. Samotné migrace Flyway a jejich kontrolní
součty ověřuje AccountBlocksMigrationTest. Pro regresi se skutečnými exporty
spusťte jeho metodu restoreArchives s parametrem Maven
`-Dsquares.test.archiveDir=/absolutni/prazdny/adresar`. Stejnou absolutní cestu
předejte jako argument test-restore.sh. Používejte pouze syntetické archivy.

Po přechodu na V4 samotné vrácení starého JARu nestačí. Při návratu zastavte
všechny zápisy, odděleně uchovejte stav po chybě a obnovte ověřenou dvojici
před upgradem do nového prázdného prostředí s odpovídající verzí aplikace
a konfigurací. Ověřte V3, identity, data a přístup před přepnutím. Zápisy
po bodu zálohy budou chybět. Před přepnutím vyčíslete rozdíl a dohodněte
jejich případnou řízenou obnovu. Nepoužívejte repair, mazání historie Flyway
ani automatické odstraňování objektů.

### Správa instalací na V8–V10

Správa instalací vyžaduje úplnou úspěšnou historii SQL migrací od V1
končící přesně V8, V9 nebo V10. Ověřuje pořadí, názvy, kontrolní součty
a kontrakt funkce installation_transition. V7 ani neznámé novější verze
nejsou podporovány. Účtové příkazy nad V5 tuto podmínku nemají.

Kontrola proběhne při čtení a znovu po potvrzení v relaci zápisu. Během
čekání na potvrzení se zámky nedrží. Příkazy nespouštějte souběžně s migracemi
ani ručními zásahy do schématu. Kontrola je nezamyká a žádný upgrade neprovádí.
Při kódu 6 po potvrzení výsledek neodhadujte. Po skončení příkazu ověřte
historii pomocí vypsaného request_id, změnu automaticky neopakujte.

V následujících příkladech Bash je A celé account_id (111…), X celé
installation_id (333…) a R celé request_id (444…). UUID hráče player_id
ani UUID blokace block_id je nenahrazují. Stejné X u jiného účtu je jiná
registrace. Příklady jsou samostatné, nejde o dávku příkazů.

```bash
./account-admin.sh installations 11111111-1111-4111-8111-111111111111
./account-admin.sh installations 11111111-1111-4111-8111-111111111111 --after 33333333-3333-4333-8333-333333333333
./account-admin.sh installation 11111111-1111-4111-8111-111111111111 33333333-3333-4333-8333-333333333333
./account-admin.sh installation-history 11111111-1111-4111-8111-111111111111 33333333-3333-4333-8333-333333333333
./account-admin.sh installation-history 11111111-1111-4111-8111-111111111111 33333333-3333-4333-8333-333333333333 --before 21
./account-admin.sh installation-history 11111111-1111-4111-8111-111111111111 33333333-3333-4333-8333-333333333333 --request 44444444-4444-4444-8444-444444444444
./account-admin.sh revoke-installation 11111111-1111-4111-8111-111111111111 33333333-3333-4333-8333-333333333333
./account-admin.sh allow-installation 11111111-1111-4111-8111-111111111111 33333333-3333-4333-8333-333333333333
```

Každý výpis čte v READ ONLY jeden snímek v UTC. Seznam řadí vzestupně
podle UUID instalace, historie sestupně podle revize. Další stránka
začíná až za poslední z 20 položek. Použijte vypsaný příkaz. Hranice
--before je kladné číslo do 9223372036854775807 a nelze ji kombinovat
s --request. Stránky mohou odrážet mezitím provedené změny. Historie
obsahuje citlivé údaje včetně důvodů. Nezapisujte ji do běžných logů.

Před potvrzením porovnejte účet, hráče, platformu, poslední aktivitu,
obě ID, oba stavy a revizi. ALLOWED označuje jen stav dvojice. Účet
BLOCKED brání přístupu i při EXPIRED_PENDING. Každý nový zásah má vlastní
request_id. Uschovejte vypsaný příkaz s --request. Zadejte operátora,
skrytý důvod a přesné REVOKE či ALLOW. Platí stejné délky, pravidla
prefixů a ochrana vstupů jako u blokace. Operátor je deklarované jméno,
db_role je databázová role squares. Totožnost přihlášeného správce musí
doložit oddělená evidence přihlášení.

Při ztrátě počítače nejprve použijte block pro A. Zkontrolujte X a použijte
revoke-installation pro A/X. Ověřte potvrzenou událost a aktuální REVOKED.
Teprve potom účet odblokujte pomocí unblock se správným block_id. A/X zůstává
odvolaná. Povolení vyžaduje samostatné rozhodnutí a allow-installation.
Povolení nezaručuje okamžité obnovení lokální synchronizace.

| Kód | REVOKE a ALLOW |
|---|---|
| 0 | APPLIED po COMMIT, UNCHANGED nebo DUPLICATE při shodě aktuálního stavu s cílem. |
| 2 | Chybné argumenty, vstup nebo INVALID. |
| 3 | MISSING, chybí účet, dvojice či hledaná událost. |
| 4 | STALE, INCONSISTENT, CONFLICT, DELETED, DUPLICATE s opačným stavem nebo BLOCKED při ALLOW. |
| 5 | Zrušení, EOF, přerušení před zápisem, chybné potvrzení. |
| 6 | Nedostupná DB, neověřená historie V8–V10 nebo nejistý výsledek zápisu. |

Při nejistotě zásah neopakujte. Použijte přesně vypsaný příkaz
installation-history A X --request R. Porovnejte nalezenou původní revizi
se současnou revizí a stavem. Nenalezené R nedokazuje rollback. Původní
proces může dobíhat. Po jeho skončení znovu ověřte R. Poté načtěte detail
a před případným novým zásahem vyžádejte nové rozhodnutí správce.
Při INCONSISTENT je dostupná diagnostická historie, zápis je zastaven.

### Revize a ochrany V7 a V8

Migrace V7 uchovává `installations.revoked_at` pro server a přidává
`public.installation_events`. Aktivní registrace bez události má revizi 0.
Původní odvolání má revizi 1, původ LEGACY, přesný původní čas a neznámého
aktéra i důvod (NULL). UUID této výchozí události označuje import. Nové
události ADMIN se řadí výhradně podle revize dvojice, i při shodě času.
Liché revize znamenají REVOKE, sudé ALLOW. Složený cizí klíč váže každé
povolení na bezprostředně předchozí odvolání téže dvojice. Změny metadat
registrace nemění revizi.

Potvrzení člověkem proběhne **mimo transakci**. Jedna potvrzená operace
v jedné krátké transakci READ COMMITTED volá
`public.installation_transition(p_account uuid, p_installation uuid, p_action text, p_expected bigint, p_request uuid, p_actor text, p_reason text)`.
Očekávaná revize je povinná včetně nuly. Akce je přesně REVOKE nebo ALLOW.
UUID požadavku je globální. Aktér (1–100 znaků, bez rezervovaných prefixů
system: a migration:) je deklarace operátora, db_role je efektivní DB role.
Důvod má 1–500 znaků. Nevkládejte tajné údaje. Odmítněte prázdné a čistě
bílé řetězce, řídicí a formátovací znaky i oddělovače řádků a odstavců.
Použijte parametrizované dotazy, nezapisujte důvody, parametry ani celé
požadavky do logů. Vlastní diagnostika CLI nesmí vypisovat syrové chyby DB.

Funkce zamkne účet, poté existující instalaci FOR UPDATE a transakčně
serializuje ID požadavku i napříč účty. Čas poskytne clock_timestamp()
po čekání. Souběžná první registrace používá společný zámek účtu a primární
klíč. Správa chybějící dvojici nezakládá. Výsledek platí až po COMMIT.
CLI zápis automaticky neopakuje. Evidují se jen provedené přechody.

Výstup je jeden řádek `(outcome text, applied_revision bigint, current_revision bigint, current_revoked_at timestamptz)`.
Poslední dvě hodnoty popisují stav při rozhodnutí, nikoli při případném dřívějším
provedení. U INVALID, MISSING a CONFLICT není stav k dispozici.

| outcome | Postup |
|---|---|
| APPLIED | Uložena nová revize i stav. Zkontrolujte potvrzení transakce. |
| DUPLICATE | Původní úspěch v applied_revision, bez další změny. Porovnejte s aktuální revizí, která již může být jiná. |
| STALE | Znovu načtěte detail a vyžádejte nové potvrzení, i když se stav mezitím vrátil. |
| UNCHANGED | Při správné revizi už platí požadovaný stav. Žádná nová událost. |
| MISSING | Ověřte seznam a obě ID. Nehlaste úspěch. |
| INVALID | Opravte vstupy. |
| CONFLICT | UUID patří jinému obsahu nebo importu. Zastavte, prověřte původ a znovu načtěte detail. |
| INCONSISTENT | Zastavte a prověřte historii a stav, bez automatické opravy. |
| BLOCKED, DELETED | Žádná nová změna instalace. Neobnovujte účet. Ověřte stav účtu před novou volbou. |

Od V8 platí pro nový příkaz s platným vstupem, existující dvojicí,
konzistentní historií a aktuální revizí tato pravidla.

| Účet pod zámkem | REVOKE | ALLOW |
|---|---|---|
| ACTIVE | Odvolat | Povolit |
| BLOCKED | Odvolat bez přerušení blokace | BLOCKED bez zápisu |
| DELETED | DELETED bez zápisu | DELETED bez zápisu |

U povolené akce se shodným cílovým stavem je výsledkem UNCHANGED.
V7 u BLOCKED odmítá obě nové akce. Rozhoduje stav po získání zámku
účtu. Po potvrzeném odblokování či expiraci čekající příkaz vidí ACTIVE,
po rollbacku zůstává původní stav. I po dosažení scheduled_end_at platí
otevřená blokace, dokud ji neuzavře správa účtu. Instalace sama účet
neodblokuje. Nesoulad stavu a otevřené blokace nebo budoucí začátek
otevřené či budoucí ukončení uzavřené blokace při REVOKE znamená INCONSISTENT.

Při ztrátě počítače zablokujte účet A, odvolejte A/X a ověřte potvrzení.
Po odblokování A zůstává A/X odvolaná až do výslovného ALLOW.
A/Y a B/X mají vlastní stav. Odvolání neukončuje relace Keycloaku,
nerozlišuje fyzické kopie stejného ID, nemá expiraci a neurčuje historické
bodování. ALLOW na serveru neodstraní uložený zákaz v klientovi 4.7.1.
Uživatel v dialogu účtu zvolí „Ověřit a pokračovat“ a potvrdí obě ID.

Přesné opakování dříve potvrzeného ALLOW během blokace i REVOKE po
pozdějším povolení vrátí DUPLICATE bez zápisu. Původní applied_revision
nedokládá současný stav. Ověřte current_revision a current_revoked_at.
Jiné UUID znamená nový příkaz i při stejné akci.

Trigger chrání historii před UPDATE, DELETE a TRUNCATE. Funkce jsou
SECURITY INVOKER s omezeným search_path a bez EXECUTE pro PUBLIC.
Vlastník může přímo měnit stav, vložit řádek, změnit funkce nebo vypnout
ochrany. Nejde o nezměnitelný externí audit. Přímé zápisy nejsou podporovanou
správou. Záloha obsahuje citlivé auditní údaje.

Kontrola V7 až V10 navíc ověřuje řetězec revizí a přesný čas otevřeného odvolání,
ochrany, práva a skutečné přechody s rollbackem. Sonda pod rolí squares
rozlišuje V7 od V8 a novějších podle odvolání při blokaci a ověřuje také zákaz ALLOW
a stav po odblokování na syntetické dvojici. Konzistence snímku
nezaručuje aktuálnost. Před obnovením zápisů ověřte proti nezávislému
zdroji všechna pozdější rozhodnutí. Starší záloha sama nedokáže
rekonstruovat chybějící odvolání ani povolení. Při nejistotě zápisy
neotevírejte. Shoda identit obou DB zůstává samostatnou kontrolou RESTORE-01.
Před používáním zákazů je nutná řízená aktualizace zapisujících klientů,
protože 4.7.0 může po 403 vyřadit výsledek do DEAD. Laboratorní ověření
samo o sobě nepovoluje provozní aktivaci.

## Aktualizace z 4.7.0

1. Zajistěte servisní okno, ověřený nouzový přístup a kroky 1–3. Ověřte projekt,
   skutečný svazek pgdata, vlastníky obou databází, počty účtů a poslední výsledky.
   Uchovejte původní balíček, konfiguraci, .env, secrets včetně identity_admin,
   časovače a zálohy. Zamezte souběhu s úlohami. Pro společný bod obnovy zastavte
   zápisy obou služeb. Ještě starými skripty proveďte `bash backup.sh` a
   `bash restore-test.sh`. Zkontrolujte i obnovitelnost šifrované kopie mimo hostitele.
2. Po rezervaci IP doplňte TRAEFIK_TRUSTED_IP do existujícího .env **ještě před výměnou
   compose.yaml**. Zachovejte všechny ostatní hodnoty. Ověřte starý model i funkčnost
   záloh. Nový balíček rozbalte vedle do adresáře 0700, připravte tam chráněné kopie
   aktuálního .env a potřebných souborů secrets se stejnými právy. Nepoužívejte symlinky.
   Spusťte tam jen následující kontroly, žádné up. Ověřte shodu pinů, cest a projektu.

```bash
docker compose config --quiet
docker compose config --images db
bash start.sh --check
```

3. Po úspěchu vyměňte pouze distribuované soubory v původním adresáři, pomocí
   přejmenování místo přepisování otevřeného JARu. Zachovejte místní stav, projekt
   a původní volume. Nespouštějte --new ani --bootstrap. V původním adresáři zopakujte
   kontroly a postup běžného startu výše včetně porovnání ID. Ověřte data, role,
   obě přihlášení, funkční testy, obnovu přes soubor i stdin a časovače. Pak krok 4.
   Odstraňte bezpečně dočasné kopie tajemství. Při neúspěchu nepokračujte k odebrání účtu.

## Návrat na 4.7.0

Tento postup pro stejný svazek platí pouze před aplikací V4. Po aplikaci V4
použijte návrat z ověřené zálohy popsaný výše.

Zastavte zápisy a ověřte kompatibilitu schémat. Uchovejte stav po chybě. Vraťte
původní distribuované soubory včetně JARu a odpovídající .env, zachovejte stejný
projekt, pgdata a původní secrets. Starý Compose vyžaduje skutečný identity_admin,
znovu jej připojí a důvěřuje širší síti. Pokud chybí, obnovte původní soubor z důvěryhodné
kopie. Návrat konfigurace neobnoví smazaný účet. Nepoužívejte starý init.sh k opravě.

```bash
docker compose config --quiet
docker compose ps -a db
db_id=$(docker compose ps -q db) && test -n "$db_id" && test "$(docker inspect --format '{{.State.Running}} {{.State.Health.Status}}' "$db_id")" = 'true healthy' || exit 1
docker inspect --format '{{range .Mounts}}{{println .Destination .Name}}{{end}}' "$db_id"
```

Porovnejte skutečný mount s původním ověřeným pgdata. Při rozdílu, chybě nebo
nezdravé DB nepokračujte. Oba následující příkazy vyžadují zdravou DB. Spouštějte
je jednotlivě. Při nedokončeném čekání použijte `docker compose ps -a` a zkontrolujte
stav i zdraví konkrétního kontejneru. Pokud tentýž kontejner později přejde do
healthy, po ověření dat a přístupu pokračujte dalším krokem bez jeho opětovného
vytváření. Nepoužívejte nový bootstrap.

```bash
docker compose up -d --no-deps --force-recreate --wait --wait-timeout 420 squares-id
docker compose up -d --no-deps --force-recreate --wait --wait-timeout 420 squares-api
```

Ověřte zdraví, přístupy, účty, výsledky a zálohy. Nikdy nemažte volume. Při pochybnosti
o datech postupujte podle nouzové obnovy v odděleném prostředí.

## Externí test snapshotů mimo repozitář

Poslední doložený `/opt/backup/scripts/restore-test.sh` má SHA-256
`850f5646af7a9cfebbc60a957f328f0cead9d66e3b52d7d69bdd206e567aad37`.
Vyžaduje secrets/identity_admin s režimem 0444. V R2 jej ponechte na disku bez
připojení k běžné službě. Nevytvářejte náhradu. Před vyřazením musí správce upravit
externí kontrolu, nejprve porovnat aktuální hash a rozlišit verzi podle ověřeného
manifestu a konfigurace. Neznámou nebo neúplnou variantu odmítnout.

- Starší snapshot musí obsahovat původních 16 distribuovaných souborů a povinný
  identity_admin. Další generace má 20 souborů včetně compose.bootstrap.yaml,
  start.sh, identity-check.sh a keycloak.sh. Část 3 má 22 souborů. Před nasazením
  doplňte mimo repo inventář a test obnovy o account-admin.sh a account-admin.py,
  kontrolu vlastníka admin, režimů 0700 a 0600, LF, neprázdnosti, běžných souborů
  bez symlinků a shody s důvěryhodným manifestem. Ověřte také TRAEFIK_TRUSTED_IP.
  Zachovejte samostatné seznamy pro 16, 20 a 22 souborů. Pro databáze ověřte
  verze V3 až V10 včetně příslušných funkcí, práv a skutečných přechodů po obnově
  bez ACL. Záloha nesmí být zdrojem spouštěného administrátorského kódu.
- Pouze u nové varianty může být po schválení identity_admin volitelný. Je-li přítomen,
  vždy ověřte běžný soubor bez symlinků, neprázdnost, očekávaného vlastníka a 0444.
  Neoslabujte žádnou jinou kontrolu. Zachovejte ochranu historických kopií.
- Nespouštějte skripty ze snapshotu jako root. Použijte důvěryhodný živý skript jako
  admin s omezeným prostředím a lokálním .env. Ověřte všechny generace izolovaně a po změně
  čerstvý vzdálený snapshot. Až poté rozhodněte samostatně o vyřazení souboru.

```bash
bash /opt/docker/apps/squares/restore-test.sh - < /bezpecna/cesta/current.tar
```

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

## Nouzová obnova

Při ztrátě přístupu použijte nejprve nezávislého správce. Pokud žádný nezbývá, po
záloze zastavte všechny uzly Keycloaku a postupujte podle [obnovy správce Keycloak](https://www.keycloak.org/server/bootstrap-admin-recovery)
pomocí vyhrazeného příkazu bootstrap-admin se stejnou databází, uživatelem a parametry.
Heslo načtěte bezpečně ze souboru, nevkládejte je do argumentů. Při vynuceném MFA
zvažte dočasný servisní účet podle dokumentace. Po obnově ověřte stálý přístup a
dočasný účet odstraňte. Nikdy nepoužívejte instalační overlay k obnově existujícího master.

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
docker compose exec -T db psql -X -U postgres -d squares -v ON_ERROR_STOP=1 -c 'ALTER DEFAULT PRIVILEGES FOR ROLE squares REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC'
docker compose exec -T db pg_restore -U postgres -d squares --role=squares --no-owner --single-transaction --exit-on-error < "$tmp/squares.dump"
docker compose exec -T db pg_restore -U postgres -d identity_db --role=identity_app --no-owner --single-transaction --exit-on-error < "$tmp/identity_db.dump"
rm -f "$tmp/squares.dump" "$tmp/identity_db.dump" "$tmp/SHA256SUMS"
rmdir "$tmp"
```

Před přepnutím provozu ověřte účty, poslední výsledky a obnovu klíčů. Zabraňte současnému
směrování dvou instalací na stejnou adresu. Potom použijte běžný start přes `bash start.sh`, zopakujte funkční testy
a zaznamenejte skutečné RPO a RTO. Test importu sám o sobě neověřuje obnovu celého VPS.
