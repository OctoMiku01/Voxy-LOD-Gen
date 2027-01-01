# Voxy LOD Gen

Eigenständige Fabric-Mod (`lodgen`, MIT-Lizenz, GitHub `OctoMiku01/Voxy-LOD-Gen`, lokaler Ordner `voxy-lodgen`) für Minecraft 26.3 und 26.2. Generiert ferne Welt-LODs für Voxy auf eigenen Worker-Threads, ohne echte Chunks zu laden oder zu speichern, inkl. 3D-Karte, Horizont-Modus, Strukturmarkern und Dedicated-Server-LOD-Cache.

## Tech-Stack & Architektur

- **Plattform:** Java 25, Gradle (Kotlin DSL, `build.gradle.kts`), non-remapping Fabric Loom (`1.19.2` auf `main` / `1.18.3` auf `mc/26.2`), Fabric API (`0.164.0+26.3` / `0.161.0+26.2`).
- **Optionale/Compile-Abhängigkeiten:**
  - `voxy` (`compileOnly`, nicht gebundelt): auf `main` (26.3) via Modrinth-Maven (`voxy_version` in `gradle.properties`); auf `mc/26.2` über lokales Jar (`voxy_jar=../voxy/build/libs/...`).
  - `modmenu` (`compileOnly`, optional für In-Game-Konfigurationsbildschirm).
- **Entrypoints (`io.github.octomiku01.lodgen`):** `LodGen` (`main`), `client.LodGenClient` (`client`), `client.LodModMenu` (`modmenu`).
- **Zentrale Server-/Kernklassen:**
  - Generierung & Drosselung: `LodGenerator`, `LodWorkerThread`, `LodChunkBuilder`, `LodChunk`, `LodLight`, `LodStructures`, `LodPerformance`, `LodConfig` (`config/lodgen.json`).
  - Cache, Horizon, Pregen & Diagnose: `LodCache` (`<world>/lodgen/cache`, Default `cacheSize = 15360` MB, übersetzt Block-/Biom-IDs über `cache/mappings` bei Mod-Updates), `SavedChunks`, `LodHorizon`/`LodHorizonSampler`/`HorizonStyles`/`VoxyCoarseSink` (Fast-Horizon direkt in Voxy `L4..L1`, Start mit 64-Chunk-Nahbereich bis `L1` + vollem `L4`-Panorama, pro-Biom-Bäume/Oberflächen, In-Place-Verfeinerung ohne Oktree-Lücken; Nether mit Decke bei `logicalHeight`), `RealChunks` (pro Chunk echt oder Platzhalter), `RealChunkIngest` (Übergabe echter LODs an Voxy), `LodPregen`, `LodBench`/`LodBenchReport`, `LodCompare`, `StructureMarkers`/`StructureScan`.
  - Auslieferung & Payloads: `VoxySink`, `VoxyCoarseSink`, `CoarseSink`, `NetworkSink`, `FarPlayers`, `LodChunkPayload`, `LodCoarseHorizonPayload`, `HorizonStylesPayload`, `HorizonReceiptPayload`, `VoxyMarkerPayload`, `FarEntitiesPayload`, `Map*Payload`.
- **Client & 3D-Karte:** `client.ClientLodReceiver`, `client.ClientHorizonReceiver`, `client.FarEntities`, `client.VoxyMarker` (Auto-Reset über `lodgen-marker`), `client.LodDebugEntry` (F3-Zeile) sowie `client.map.*` (`MapScreen`, `MapCamera`, `MapStructures`, `MapPlayers`, `MapProgress`, `MapContextMenu`, `ShaderMap`, adaptiert aus dem MIT-lizenzierten 3D Maps Voxy Addon, siehe `THIRD_PARTY_NOTICES`).
- **Mixins:** `src/main/resources/lodgen.mixins.json` (Weltgen/Server + `map.*`) und `src/main/resources/lodgen.voxy.mixins.json` (`required: false`, gesteuert über `VoxyMixinPlugin`; u. a. `WorldUpdaterMixin`, `ModelFactoryMixin`, `NodeManagerMixin`, `WorldSectionMixin`).
- **Laufzeitdaten & Konfiguration:**
  - `config/lodgen.json` (Einstellungen inkl. `radius`, `featureRadius`, `horizonRadius`, `mapRadius`, `performance`, `tickTimeLimit`, `cacheSize`, `playerRadius`/`playerMapRadius`).
  - `<world>/lodgen/cache/<dim>/{terrain,details}` + `cache/mappings` (Server-LOD-Cache), `<world>/lodgen/players/<uuid>/` (Fortschritt & `voxy-marker.txt`).
  - `lodgen/bench/` im Spiel-/Serverordner (Benchmark-Berichte), `lodgen-marker` neben Voxys Client-Speicher (Auto-Reset).

## Build, Test & Ausführung

```powershell
.\gradlew.bat build      # Baut Jar + Sources-Jar unter build\libs\voxy-lodgen-<mod>+<mc>.jar
.\gradlew.bat runClient  # Startet Dev-Client
.\gradlew.bat runServer  # Startet Dev-Server mit -Dlodgen.benchmark=true (Headless-Benchmark am Spawn)
```

- Auf **`mc/26.2`** in einem separaten Worktree muss `voxy_jar` ggf. absolut übergeben werden: `.\gradlew.bat build -Pvoxy_jar=C:\Users\octom\Documents\GitHub\voxy\build\libs\<datei>.jar`.
- In-Game-Befehle für Tests & Diagnose: `/lodgen status [all]`, `/lodgen pause [all]`, `/lodgen resume [all]`, `/lodgen performance <preset>`, `/lodgen reset`, `/lodgen bench [radius]`, `/lodgen compare`, `/lodgen pregen [radius|stop]`.

## Branches, Versionierung & Release

- **`main`**: Minecraft 26.3 (`0.5.x`, aktuell `0.5.16`), `Latest`-Release auf GitHub.
- **`mc/26.2`**: Minecraft 26.2 (`0.4.x`, aktuell `0.4.26`), aktive Spielversion des Nutzers – wird parallel gepflegt, kein Stonecutter.
- **Versionsschema:** Strikt getrennt halten (`0.5.x` = 26.3, `0.4.x` = 26.2; nie `0.5.x` für 26.2 verwenden). Feature-Branches: `features/<name>` und `features/<name>-26.2`.
- **Veröffentlichung:** GitHub Releases und CurseForge – **kein Modrinth**. Tags `v<mod>-<mc>`, Assets `voxy-lodgen-<mod>+<mc>.jar` + `-sources.jar` (beim GitHub-API-Upload `+` als `%2B` URL-kodieren; 26.2-Releases nicht als `Latest` markieren).
- **Re-Release statt Versions-Bump:** Für Nachträge zur aktuellen Version werden neue Commits auf `main`/`mc/26.2` gepusht, die bestehenden Tags `v<mod>-<mc>` verschoben (Force-Push) und die Jar-Assets im Release ersetzt (kein neuer `Version x.y.z`-Commit). Nutzer darauf hinweisen, dass Spieler mit bereits geladener Jar dann keine Update-Meldung erhalten.

## Wichtige Konventionen & Besonderheiten

- **Rechte:** `LodPermissions` fragt Fabrics `fabric-permission-api-v1` (in der Fabric API von 26.2 und 26.3 enthalten, gleiche Schnittstelle); ohne Antwort einer Rechte-Mod entscheidet OP-Level 2. IDs `lodgen:<name>`, in LuckPerms `lodgen.<name>` (`status.all`, `pause.all`, `performance`, `pregen`, `bench`, `fullreach`). Neue Admin-Befehle immer darüber absichern, nie direkt über `Commands.hasPermission`.
- **Geänderte Standardwerte:** `config/lodgen.json` enthält immer alle Einstellungen, ein neuer Standardwert erreicht bestehende Dateien also nicht. Soll er es, in `LodConfig.load()` über `version` einmalig anheben (so beim Horizont: Dateien ohne `version` mit `horizonRadius` 0 bekommen den Standard).
- **Features lesen weit:** Features mancher Mods (Flüsse) lesen Chunks, die 2 oder mehr entfernt sind; Vanilla hat dort bis 8 Chunks weit welche, oft noch leere. `LodChunkBuilder.FeatureRegion` liefert sie: am Rand der Kachel echtes Gelände (erst bei Bedarf erzeugt), weiter draußen leere Chunks. Fehlt so ein Chunk, scheitert die ganze Kachel.
- **Horizont statt Terrain:** Chunks ohne Details baut die Mod nur noch, wo der Horizont nicht hinkommt (`LodGenerator.leftToHorizon`), sonst verschwänden seine Bäume, bis die Details da sind; das gilt auch für Aufträge anderer Spieler (`shareTask`). Der Terrain-Durchgang läuft trotzdem, er verschickt echte Chunks und Details aus dem Cache. Ändert sich, ob ein Spieler den Horizont bekommt, beginnen die Durchgänge neu. Für die 3D-Karte hat jeder Spieler einen zweiten Horizont-Durchgang (`Watcher.focusWalk`), nie gleichzeitig mit dem ersten; er liest die Kartenposition direkt, weil die Karte im Einzelspieler die Server-Ticks anhält.
- **Weltboden im Horizont:** Abschnitte der groben Stufen reichen weit unter die Welt (L2 bis y -128, L4 bis -512). Zellen ganz unter `minY` müssen Luft bleiben (`VoxyCoarseSink`), sonst stehen dort Blöcke, die `seedUnlinkedChildren` bis in die feinen Stufen weitergibt; auffällig vor allem unter Tiefsee.
- **Horizont-Höhen:** `LodHorizonSampler` misst Gelände ohne Höhlen (`min(…, noodle)` und `range_choice(terrain, min(terrain, entrances), …)` werden entfernt). Auf 26.3 stehen die Dichtefunktionen hinter Verweisen und müssen vorher mit `RESOLVE_REFERENCES` aufgelöst werden, sonst greift keine Strukturerkennung. Prüfen mit `-Dlodgen.horizonBench=true`; 26.2 und 26.3 müssen beim selben Seed gleiche Höhen liefern.
- **Horizont-Zustellung:** Bei Netzwerkspielern gilt eine Section erst als fertig, wenn der Client sie mit `HorizonReceiptPayload` bestätigt; Unbestätigtes wird beim nächsten Beitritt oder nach einem Dimensionswechsel neu gesendet. Alte Clients ohne diesen Payload zählen beim Senden. Gescheiterte Sections nie als fertig speichern.
- **Horizont und echte Chunks:** Ob ein Chunk echt ist, sagt nur `RealChunks`, nie Voxys Oktree (eine `L0`-Section hält 2×2 Chunks). Alles Echte läuft durch `WorldUpdater.insertUpdate` (`WorldUpdaterMixin`) und wird dort vermerkt; Bestände aus früheren Starts erkennt `RealChunks.search` daran, dass Platzhalter immer aus gleichen 2×2×2-Würfeln bestehen. Platzhalter in `L0` deshalb nie feiner als dieses Raster schreiben. Einfügen echter Sections (Lese-Sperre) und Horizont (Schreib-Sperre) schließen sich je 32×32-Chunk-Gebiet aus. Voxy fügt verzögert auf eigenen Threads ein, der Client-Thread darf nie auf diese Sperren warten. Fortschrittsdateien in Dimensionen mit Decke haben `FORMAT_CEILING`.
- **Horizont-Aussehen:** `L1` bis `L3` setzen Bäume an dieselben Stellen (`hasTree`/`treeCenter` in `VoxyCoarseSink`), nur `L4` streut eigenständig. Pro Biom gibt es eine Baumart: `analyzeTrees` nimmt die mit dem größten Wert aus Anzahl × Höhe, sonst gewinnen im Dschungel die Büsche. Chancen in Minecrafts Zufallsauswahl werden nacheinander gewürfelt, nicht addiert. Die Dichte folgt gemessenem Gelände (`treeDensity`: ein Baumversuch bedeckt etwa 8 % eines Chunks); unter `SPARSE_DENSITY` steht der Wert für Bäume pro Chunk, darüber für die Chance je 8×8-Zelle. In Badlands wachsen Bäume nur oberhalb des Höhenbands. L1 übernimmt die Höhen an den Noise-Zellecken aus L2 (`LodHorizon.l2Heights`, 2 KB je Section), nur bei 4er-Zellen im Normalmodus; das Ergebnis muss mit der Neuberechnung identisch bleiben. Biome (je 4×4×4 Blöcke) und Insel-/Höhlenspannen (je Noise-Zelle) merkt sich jeder `LodHorizonSampler` kurz. Vergleichstests: Vanillas Biomsuche entscheidet Gleichstände nach der vorherigen Abfrage im Thread, einzelne abweichende Grenzspalten sind also kein Fehler. Oberflächen liest `HorizonStyles` aus den echten Oberflächenregeln; auf 26.3 stehen Regeln und Bedingungen hinter `HolderHolder`-Verweisen und müssen aufgelöst werden. Rauschbedingungen werden an 128 Stellen mit festem Seed (nie dem Welt-Seed) ausgewertet, der häufigste Block gewinnt; pro Biom gibt es nur einen Block. Höhen- und Wasserbedingungen rechnen wie Minecraft `y + Tiefe >= Anker + Oberflächentiefe * Faktor`.
- **Horizont-Budget:** Nur das Panorama des Hosts bekommt alle Threads; Netzwerkspieler sind durch `maxHorizonChunksPerSecondPerPlayer` begrenzt und dürfen die echten LODs anderer nie anhalten.
- **`README copy.md` NIEMALS anfassen oder committen:** Diese Datei ist der handgeschriebene README-Entwurf des Nutzers. Alle Dokumentations-Updates gehören ausschließlich in `README.md`; bei „alle Änderungen committen“ `README copy.md` immer auslassen.
- **VoxyGen-Lizenz (`iSeeEthan/voxy_worldgen_v2`) strikt beachten:** Proprietäre Lizenz – niemals Code, Dekompilate oder Lösungen daraus übernehmen oder nachbauen; Features ausschließlich eigenständig auf Basis von Vanilla-Code entwickeln.
- **Server-Thread-Performance:** Keine teuren Snapshots wie `Map.copyOf` auf `Long`-Chunk-Keys im Server-Tick (`Long.hashCode` von `ChunkPos.pack` kollidiert quadratisch). Persistenz (z. B. `StructureMarkers`) immer mit leichtgewichtigem Snapshot und asynchronem Schreiben umsetzen.
- **Feature-Ideenliste:** Nach jedem abgeschlossenen Feature die noch offenen Feature-Ideen erneut auflisten, damit der Nutzer das nächste Thema wählen kann.
- **Git & Push:** Erst lokal testen; kein Push oder Release ohne ausdrückliche Freigabe des Nutzers.
