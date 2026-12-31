# Ověření klíčů rezervací online jmen

Tento postup se týká serveru Squares. Nezapíná odstranění účtu ani produkční vytváření rezervací. Dosavadní instalace bez rezervací a bez všech tří vlastností funguje dál. Bez ověřeného aktivního klíče nelze rezervovat.

## Oddělení dodávek

| Vlastnost Spring | Obsah |
|---|---|
| `squares.handles.keys` | Přes chráněný configtree dodat seznam dvojic `verze:Base64` oddělených čárkou. Samostatný náhodný 32bajtový klíč pro každou verzi. |
| `squares.handles.active` | Číslo verze pro nové rezervace. Lze vynechat pro instanci pouze ověřující obsazenost. |
| `squares.handles.reference-file` | Absolutní cesta k běžnému souboru s nezávislými referencemi. Obsah má stejný formát seznamu, zde se kódují 32bajtové kontrolní hodnoty. |

Použít kladná desetinná čísla 1 až 2147483647 bez znaménka a úvodních nul. Každé právě jednou. Oba seznamy musí obsahovat přesně stejné verze v libovolném pořadí. Kódování je standardní Base64 s povinným doplněním a kanonickými posledními bity. Seznam tvoří jeden řádek bez vnitřních mezer, soubor referencí je US-ASCII bez BOM. Čtečka odstraní okrajové bílé znaky kolem seznamu a čísla aktivní verze.

Klíče má spravovat úložiště tajemství. Jiný správce má samostatnou cestou vydat referenční soubor z důvěryhodného zdroje, chránit jeho integritu a schválit vazbu na verze. Účet dodávající klíče nesmí měnit reference ani cestu k nim. Chránit i prioritu zdrojů Spring, nadřazený adresář, odkazy, parametry procesu a oprávnění k připojení souboru. Serveru připojit soubor pouze pro čtení. Aplikace čte soubor při vytvoření komponenty, neověřuje oprávnění úložiště a sama nic nezapisuje. Reference neukládat společně s klíči nebo obnovovanou DB. Nedávat materiál do argumentů příkazů, repozitáře, logů, diagnostických výpisů nebo hlášení incidentu.

## Vytvoření reference mimo server

1. V odděleném důvěryhodném prostředí vybrat ověřený originál klíče pro danou verzi. Neodvozovat očekávání zpětně ze souboru právě doručeného na kontrolovaný server.
2. Sestavit přesné bajty zprávy spojením ASCII textu `squares:handle-key-check:v1`, jediného bajtu 0x00 a ASCII zápisu kanonického čísla verze. Bez konce řádku, BOM, další nuly či mezer. Například pro verzi 12 jsou poslední tři bajty 00 31 32 v hexadecimálním zápisu.
3. Vypočítat HMAC-SHA-256 s 32 bajty ověřeného klíče nad těmito bajty. Zakódovat přímo 32 bajtů výsledku do standardní Base64. Spojit s číslem verze a dvojtečkou. Schválený seznam předat do chráněného souboru bez výpisu do konzole. Nepoužívat rezervované jméno jako kontrolní zprávu.
4. Zkontrolovat seznam proti nezávislému aktuálnímu inventáři všech používaných a připravených verzí. Vstupy pro rezervace jmen nadále tvoří ASCII `squares:reserved-handle:v1`, 0x00 a normalizovaný ASCII handle. Neukládat kontrolní hodnoty do reserved_handles.

## Rotace a kontrola před otevřením zápisů

1. Pozastavit zápisy při změně důvěryhodných vstupů. Zkontrolovat úplnost evidence a seznam `SELECT DISTINCT key_version FROM reserved_handles ORDER BY key_version` proti schválenému inventáři. Prázdná evidence sama neprokazuje, že se při obnově neztratily rezervace.
2. Při rotaci 1 → 2 nejprve všem instancím dodat obě dvojice a odpovídající reference, aktivní ponechat 1. Restartovat všechny instance. Kontrola zahrnuje i předem připravené verze. Výměna souboru za běhu se neprojeví bez restartu.
3. Před otevřením zápisů nezávisle potvrdit původ a aktuálnost obou dodávek a izolované ověření povoleného, obsazeného i rezervovaného jména. Ověřit absence chyb při startu a pokrytí všech verzí databáze. Samotné spuštění procesu ani úspěšný GET nestačí. Při pochybnostech zápisy neotevírat.
4. Teprve poté koordinovaně přepnout aktivní verzi na 2, restartovat, znovu ověřit a otevřít schválené zápisy. Číslo verze nikdy znovu nepoužít pro jiný klíč. Starou verzi zachovat po celou dobu existence rezervací i jejich obnovitelných kopií. Nový MAC nelze získat pouze ze starého MAC. Rotace nepřepisuje záznamy V9.

## Porucha a obnova

Při chybě načtení, struktury nebo porovnání se nepoužije žádná část vadné sady. Diagnostika uvádí pouze obecný druh závady. Nové přidělení a změna handle vrátí 503 handle-check-unavailable, čtení a práce s nezměněným vlastním handle zůstanou dostupné. Chybějící pokrytí DB se kontroluje až v transakci po čekání na zámky. Neopravovat stav smazáním rezervací, odvozením nové reference z podezřelého klíče ani vypnutím ověřování.

Obnovit ze samostatných důvěryhodných zdrojů databázi, pozdější rezervace, klíče a jejich reference. Porovnat se záznamem schválené generace mimo obnovovanou infrastrukturu. Při mezeře v historii ponechat zápisy uzavřené. Po nápravě restartovat a zopakovat kontroly. Společnou podvrženou výměnu klíče i reference či návrat všech podkladů do minulosti nelze z lokální shody rozpoznat. Vyžaduje oddělené odpovědnosti, nezávisle podepsaný aktuální inventář a ochranu proti návratu ke staršímu vydání. Tuto provozní ochranu server sám neposkytuje. Přímé SQL a starší zapisovače musí být samostatně omezeny.
