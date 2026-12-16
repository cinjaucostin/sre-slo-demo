# Arhitectura PoC-ului SRE

Ce am definit în acest proof of concept și cum funcționează fiecare componentă: rolul ei, de unde ia datele, ce face cu ele și cine le consumă.

Pentru pornire și experimente, vezi [README.md](README.md).

## Pe scurt

Două microservicii Spring Boot, **orders** și **payments**, cu **trei SLO-uri** definite pe ele. În jurul lor e stack-ul care:

- **măsoară** (Micrometer → Prometheus);
- **evaluează** SLO-urile și burn rate-ul (reguli generate de Sloth);
- **alertează** (Alertmanager);
- **ajută la investigare** (trace-uri în Tempo);
- **afișează** totul (Grafana).

Totul rulează local în Docker Compose, cu porturile legate doar la `127.0.0.1`.

## 1. Contractul SRE

### SLO-urile

| SLO | Serviciu | SLI: ce numărăm | Țintă (30 de zile) | Error budget |
|---|---|---|---|---|
| `requests-availability` | orders | request-uri **fără 5xx** / total request-uri | 99.9% | 0.1% din request-uri (echivalent cu ~43 min de cădere totală) |
| `requests-latency` | orders | request-uri **sub 300ms** / total request-uri | 99% | 1% din request-uri pot fi mai lente |
| `requests-availability` | payments | request-uri **fără 5xx** / total request-uri | 99.9% | 0.1% din request-uri |

Pentru toate trei:

- Se exclude `/actuator/*` (health, metrici, chaos), ca să numărăm doar traficul real.
- Doar **5xx** e eroare. Un 4xx e vina clientului și nu consumă budget.
- Sursa de adevăr: [observability/sloth/orders.yaml](observability/sloth/orders.yaml) și [payments.yaml](observability/sloth/payments.yaml).

### Alertele

Fiecare SLO are două alerte pe **burn rate**, adică viteza cu care se consumă budget-ul. 1× înseamnă că budget-ul se termină exact în 30 de zile.

| Alertă | Severitate | Pornește când | Ce înseamnă |
|---|---|---|---|
| **page** | `critical` | 5m **și** 1h > 14.4×, **sau** 30m **și** 6h > 6× | Incident acum: 2% din budget dispare într-o oră |
| **ticket** | `warning` | 2h **și** 1d > 3×, **sau** 6h **și** 3d > 1× | Degradare lentă, de rezolvat în program |

Fereastra scurtă confirmă că problema e încă activă. Fereastra lungă confirmă că nu e doar un vârf de câteva secunde.

Mai e o alertă scrisă de mână, **`ServiceDown`**: `up == 0` timp de 1 minut. Ea acoperă cazul în care serviciul e complet căzut și nu mai raportează metrici, deci SLI-ul nu are cum să vadă problema.

## 2. Fluxul datelor

```
    (1) 15/s GET + 5/s POST                  (2) POST /payments
  ┌────────┐                    ┌──────────┐                    ┌──────────┐
  │ k6     │ ─────────────────► │ orders   │ ─────────────────► │ payments │
  └────────┘                    └──┬────┬──┘                    └──┬────┬──┘
                                   │    │     + traceparent        │    │
                                   │    │                          │    │
          ┌────────────────────────┴────┼──────────────────────────┘    │
          │ (3) metrici, pull la 15s    │                               │
          │                             └──────────────────────┬────────┘
          │                           (4) span-uri, OTLP push  │
          │                                                    │
          ▼                                                    ▼
  ┌───────┴────────┐    (5) metrici din span-uri          ┌────┴────┐
  │ Prometheus     │ ◄─────────────────────────────────── │ Tempo   │
  └──┬─────────┬───┘                                      └────┬────┘
     │         ▲            (remote write)                     ▲
     │         └──────────────┐                                │ (8) trace după ID,
     │ (6) alerte             │ (7) PromQL                     │     TraceQL
     ▼                        │                                │
 ┌───┴──────────┐     ┌───────┴────────────────────────────────┴────┐
 │ Alertmanager │◄────│ Grafana                                     │ ◄── tu, în browser
 └──────────────┘     └─────────────────────────────────────────────┘
                 (9)
```

| # | De la → către | Ce circulă | Cine inițiază |
|---|---|---|---|
| (1) | k6 → orders | trafic HTTP sintetic | k6 |
| (2) | orders → payments | apelul de plată, cu header-ul `traceparent` | orders |
| (3) | orders, payments → Prometheus | metrici, plus exemplars cu `trace_id` | **Prometheus trage** (pull, la 15s) |
| (4) | orders, payments → Tempo | span-uri | **serviciile împing** (push, OTLP) |
| (5) | Tempo → Prometheus | metrici calculate din span-uri, pentru harta serviciilor | Tempo împinge (`remote_write`) |
| (6) | Prometheus → Alertmanager | alertele active | Prometheus împinge |
| (7) | Grafana → Prometheus | interogări PromQL, inclusiv exemplars | Grafana, la fiecare refresh |
| (8) | Grafana → Tempo | trace după ID, căutări TraceQL, harta serviciilor | Grafana, la cerere |
| (9) | Grafana → Alertmanager | lista alertelor active | Grafana, la cerere |

Metricile sunt **trase** de Prometheus, trace-urile și alertele sunt **împinse**, iar Grafana doar **interoghează**: nu stochează date.

## 3. Componentele

### payments (Spring Boot 4.2, Java 25)

- **Rol:** serviciul din spate, care simulează procesarea plăților.
- **De unde ia datele:** request-uri `POST /payments` de la orders, cu header-ul `traceparent`.
- **Ce face:** așteaptă 20–60ms (latență de bază simulată), aplică eventualul chaos configurat, apoi răspunde `APPROVED` cu un ID generat. Continuă trace-ul început de orders.
- **Unde trimite / cine consumă:**
  - răspunsul HTTP ajunge la orders;
  - metricile de pe `/actuator/prometheus` sunt citite de Prometheus;
  - span-urile sunt trimise în Tempo;
  - logurile JSON (format ECS, cu `traceId` și `spanId`) merg pe stdout. Le vezi cu `make logs`; încă nu le colectează nimeni.

### orders (Spring Boot 4.2, Java 25)

- **Rol:** serviciul folosit direct de utilizatori. Are două dintre cele trei SLO-uri.
- **De unde ia datele:** request-uri de la k6:
  - `GET /orders/{id}`: răspuns sintetic în 5–30ms;
  - `POST /orders`: 5–20ms local, plus apelul către payments.
- **Ce face:** la `POST` apelează payments, cu timeout de 1s la conectare și 2s la citire. Pornește trace-ul (k6 nu trimite `traceparent`) și îl propagă către payments. Erorile de la payments sunt traduse în coduri clare:

  | Ce se întâmplă cu payments | orders răspunde |
  |---|---|
  | răspunde cu eroare | **502** |
  | nu e disponibil | **503** |
  | nu răspunde în 2s | **504** |
  | chaos injectat chiar în orders | **500** |

  Decizia importantă: **o problemă din payments consumă și budget-ul lui orders**, exact cum ar resimți-o un utilizator.
- **Unde trimite / cine consumă:** răspunsurile ajung la k6; metricile, span-urile și logurile, la fel ca la payments.

### Micrometer + Actuator (în fiecare serviciu)

- **Rol:** instrumentarea. Fără ele nu există SLI-uri.
- **De unde ia datele:** Spring MVC și `RestClient` creează automat o *observație* pentru fiecare request primit sau trimis.
- **Ce face:**
  - din fiecare observație rezultă metrica `http_server_requests_seconds`, cu `_count`, `_sum` și `_bucket{le=...}`, și etichetele `application`, `uri`, `method`, `status`, `outcome`, `exception`;
  - le ține în memorie, în `MeterRegistry`;
  - configurarea din `application.yml` adaugă eticheta `application`, histograma și **bucket-uri exacte la 100ms, 300ms, 500ms și 1s** (`le="0.3"` e baza SLI-ului de latență);
  - Actuator expune endpoint-urile `/actuator/health`, `/actuator/prometheus` și `/actuator/chaos`.
- **Unde trimite / cine consumă:** nu trimite nimic. Expune text la `GET /actuator/prometheus`, pe care îl citește Prometheus. Cu tracing activ, unele bucket-uri au atașat un **exemplar**: `trace_id`-ul unui request real.
- **Dependențe:** `spring-boot-starter-actuator` și `micrometer-registry-prometheus`.

### Tracing: Micrometer Tracing + OpenTelemetry (în fiecare serviciu)

- **Rol:** transformă aceleași observații în **span-uri** și le leagă în trace-uri, peste granițele serviciilor.
- **De unde ia datele:** observațiile Micrometer (request primit, apel `RestClient`) și header-ul `traceparent` de la apelant.
- **Ce face:**
  - generează `traceId` și `spanId`, prin bridge-ul `micrometer-tracing-bridge-otel` și SDK-ul OpenTelemetry;
  - adaugă `traceparent` la apelurile `RestClient` către payments. Merge pentru că `RestClient`-ul e construit din `RestClient.Builder`-ul injectat de Spring;
  - pune `traceId` și `spanId` în MDC, deci în fiecare linie de log;
  - atașează `trace_id` la bucket-urile histogramei, ca exemplars;
  - **nu exportă** span-urile pentru `/actuator/*` ([TracingConfig.java](services/orders/src/main/java/demo/orders/TracingConfig.java));
  - în `ErrorHandling.java`, `observation.error(e)` marchează ca eroare span-ul request-ului când excepția e tratată cu `@ExceptionHandler`.
- **Unde trimite / cine consumă:** span-urile pleacă în loturi, la câteva secunde, prin OTLP/HTTP către `http://tempo:4318/v1/traces`.
- **Dependență:** `spring-boot-starter-opentelemetry`. Exportul OTLP al metricilor e oprit (`management.otlp.metrics.export.enabled: false`), pentru că metricile rămân pe Prometheus.
- **Sampling:** 100%, doar pentru demo. În producție se păstrează de obicei 5–10% din trace-uri.

### Endpoint-ul de chaos (`/actuator/chaos`)

- **Rol:** injectează defecte controlate, ca să poți testa SLO-urile, alertele și trace-urile.
- **De unde ia datele:** `GET` arată starea, `POST {"errorRate": 0.2, "latencyMs": 800}` o setează, `DELETE` o resetează. Îl apelezi prin `make errors`, `make latency` și `make chaos-off`.
- **Ce face:** la fiecare request adaugă latență (cu ±25% variație) și aruncă o excepție cu probabilitatea `errorRate`. Starea e doar în memorie și se pierde la repornirea containerului.
- **Unde trimite / cine consumă:** efectele se văd în metrici și în trace-uri. Endpoint-ul e sub `/actuator`, deci apelurile către el nu intră în SLI și nu ajung în Tempo.

### k6 (`load`)

- **Rol:** înlocuiește utilizatorii reali. Fără trafic, SLI-urile nu au ce măsura.
- **De unde ia datele:** scriptul [load/load.js](load/load.js).
- **Ce face:** trimite trafic constant: 15 req/s `GET /orders/{id}` și 5 req/s `POST /orders`, deci 20 req/s pe orders și 5 req/s pe payments. Rulează nelimitat, repornește automat și reîmprospătează DNS-ul la 5s, ca să găsească orders după o recreare.
- **Unde trimite / cine consumă:** request-uri către orders. Rezultatele proprii nu le colectează nimeni.

### Prometheus (v3.17)

- **Rol:** colectează metricile, le stochează și evaluează regulile. Aici „se calculează” SLO-urile.
- **De unde ia datele:**
  - **scrape** la 15s pe `orders:8080` și `payments:8080` (job-ul `spring-boot`), plus exemplar-ele lor;
  - **scrape** pe `tempo:3200/metrics`, cu metricile de funcționare ale lui Tempo, și pe el însuși;
  - **remote write** de la Tempo: metricile din span-uri (`traces_service_graph_*`, `traces_spanmetrics_*`);
  - fișierele de reguli din `observability/prometheus/rules/*.yml`.
- **Ce face:**
  1. **Stochează** seriile pe volumul `prometheus-data`, cu retenție de **35 de zile**, ca să încapă fereastra SLO de 30 de zile. Păstrează și exemplar-ele (`--enable-feature=exemplar-storage`).
  2. La 15s rulează **recording rules**:
     - `slo:sli_error:ratio_rate5m` … `ratio_rate30d`: raportul de erori pe 8 ferestre;
     - `slo:current_burn_rate:ratio`: burn rate-ul curent;
     - `slo:period_error_budget_remaining:ratio`: cât budget a mai rămas;
     - `sloth_slo_info`: metadate despre SLO-uri.
  3. Rulează **alerting rules**. O alertă activă trece în starea `firing` și apare în seria `ALERTS`.

  În total sunt 52 de reguli, în 10 grupuri.
- **Unde trimite / cine consumă:**
  - **Alertmanager** primește alertele active (push);
  - **Grafana** îl interoghează cu PromQL;
  - tu îl poți interoga direct pe `:9090`.

### Sloth (unealtă rulată o singură dată, nu e serviciu)

- **Rol:** transformă spec-ul de SLO, câteva rânduri scrise de om, în regulile Prometheus corecte matematic.
- **De unde ia datele:** `observability/sloth/*.yaml`.
- **Ce face:** `make slo` pornește un container temporar, cu imaginea fixată prin digest. Acesta generează `observability/prometheus/rules/sloth-*.yml`, apoi Makefile-ul trimite `POST /-/reload` către Prometheus.
- **Unde trimite / cine consumă:** fișierele de reguli, citite de Prometheus. După generare, Sloth nu mai rulează.

### Alertmanager (v0.35)

- **Rol:** decide ce se face cu o alertă: o grupează, elimină duplicatele, o rutează și eventual o reduce la tăcere.
- **De unde ia datele:** alertele trimise de Prometheus, retrimise cât timp sunt active.
- **Ce face:**
  - grupează după `alertname`, `sloth_service` și `sloth_slo`;
  - așteaptă 30s înainte de prima notificare, ca alertele înrudite să ajungă în același grup;
  - repetă notificarea la 4h;
  - rutează: `severity="critical"` merge la receiver-ul **pager**, restul la **ticket**.
- **Unde trimite / cine consumă:** în demo, **cele două receivere sunt goale**, deci nu pleacă nicio notificare. Alertele se văd pe `:9093` și în Grafana. În [alertmanager.yml](observability/alertmanager/alertmanager.yml) e un exemplu comentat pentru Slack. În producție ai pune PagerDuty sau Opsgenie pe pager și Jira sau Slack pe ticket.

### Tempo (v3.1, monolitic)

- **Rol:** stochează trace-urile și răspunde la interogări despre ele. Nu are interfață proprie.
- **De unde ia datele:** span-urile trimise de orders și payments prin OTLP/HTTP, pe portul 4318 (accesibil doar în rețeaua Compose).
- **Ce face:**
  - grupează span-urile în trace-uri după `traceId` și le stochează pe volumul `tempo-data`. În producție, stocarea ar fi în object storage (S3 etc.);
  - păstrează atribute de până la 16 KB, ca stack trace-urile Java să rămână complete (implicit, 2 KB);
  - prin `metrics-generator` calculează din span-uri metricile pentru **harta serviciilor** (`service-graphs`) și **RED pe span-uri** (`span-metrics`). Configurația e în [tempo.yaml](observability/tempo/tempo.yaml).
- **Unde trimite / cine consumă:**
  - **Grafana** îl interoghează prin API-ul de pe portul 3200: trace după ID, TraceQL, harta serviciilor;
  - **Prometheus** primește metricile din span-uri (remote write) și citește metricile de funcționare ale lui Tempo (scrape).

  Metricile din span-uri **nu se folosesc pentru SLO-uri**: cu sampling sub 100%, ar reflecta doar trace-urile păstrate.

### Grafana (v13.3)

- **Rol:** interfața. Aici vezi starea SLO-urilor și de aici investighezi.
- **De unde ia datele:** trei datasource-uri, configurate din fișiere în [datasources.yml](observability/grafana/provisioning/datasources/datasources.yml):

  | Datasource | Pentru | Legătură configurată |
  |---|---|---|
  | Prometheus | toate panourile de metrici și SLO | exemplar-ele cu `trace_id` duc la datasource-ul Tempo |
  | Tempo | trace-uri, căutări, harta serviciilor | harta serviciilor citește metricile din Prometheus |
  | Alertmanager | lista alertelor active | — |

  Dashboard-ul vine tot din fișiere: [slo-overview.json](observability/grafana/dashboards/slo-overview.json).
- **Ce face:** la fiecare refresh rulează interogările și desenează rezultatele. Nu stochează metrici sau trace-uri; volumul `grafana-data` păstrează doar setările lui. Dashboard-ul **„SLO – orders & payments”** are patru părți:
  1. **Sumar:** budget-ul rămas pentru fiecare SLO și numărul de alerte page și ticket active.
  2. **Un rând repetat automat pentru fiecare SLO:** SLI pe 30 de zile, țintă, budget rămas, burn rate curent, SLI față de țintă în timp, burn rate pe 5m, 1h și 6h cu pragurile 1×, 6× și 14.4×, plus budget-ul în timp.
  3. **RED pe endpoint-uri:** cereri/s, rata de 5xx și latența p99. Pe graficul de latență apar **exemplars**: click pe un punct deschide trace-ul acelui request.
  4. **Trace-uri (Tempo):** trace-urile cu erori, request-urile lente către orders (peste 300ms) și harta serviciilor.
- **Unde trimite / cine consumă:** tu, în browser, pe `:3000`, fără login (setare valabilă doar pentru demo).

### Makefile

- **Rol:** interfața ta cu PoC-ul.
- **Ce face:**
  - `up`, `down`, `clean`: pornești, oprești sau ștergi tot stack-ul, inclusiv datele;
  - `slo`: regenerezi regulile din spec-urile Sloth;
  - `errors`, `latency`, `chaos-off`, `chaos-status`: controlezi chaos-ul;
  - `status`, `logs`: vezi starea și logurile.

  Valorile primite sunt validate, iar erorile sunt afișate clar.

## 4. Drumul unei erori: de la request la alertă și la cauză

1. k6 trimite `POST /orders`. Orders pornește un trace și apelează payments cu `traceparent`. Payments aruncă o excepție de chaos și răspunde cu **500**.
2. Orders răspunde cu **502**. Micrometer crește contoarele cu `outcome="SERVER_ERROR"` în ambele servicii. Toate cele trei span-uri (orders server, orders client, payments server) sunt marcate `ERROR`, cu excepția atașată. Ambele servicii scriu câte un log `WARN` cu același `traceId`.
3. În câteva secunde, span-urile ajung în **Tempo**. În cel mult **15s**, Prometheus face scrape și salvează contoarele, împreună cu un exemplar.
4. La următoarea evaluare, în cel mult **15s**, recording rules recalculează raportul de erori pe fiecare fereastră și burn rate-ul.
5. Când burn rate-ul pe 5m **și** pe 1h trece de 14.4×, alerta page devine `firing`. În teste a durat **~50–60s** de la începerea erorilor.
6. Prometheus trimite alerta la Alertmanager. După 30s de grupare, aceasta ajunge la receiver-ul **pager**.
7. **Investigarea**, în Grafana:
   - pe dashboard vezi ce SLO arde și cât de repede;
   - în rândul RED vezi endpoint-ul și codul care eșuează;
   - un click pe un exemplar sau în tabelul „Trace-uri cu erori” deschide trace-ul, iar trace-ul arată că eroarea a pornit din `POST /payments`, cu `ChaosException`;
   - cu `traceId`-ul din trace găsești liniile de log din ambele servicii (`make logs`, deocamdată; automat, odată cu Loki).
8. După ce problema se rezolvă, alerta page se stinge în **~18–29 min**, cât îi ia ferestrei de 30m să se golească de erori. Alerta ticket se stinge în **~50 min**.

## 5. Date persistente și porturi

| Volum | Ce păstrează | Se șterge cu |
|---|---|---|
| `prometheus-data` | metricile (35 de zile) și exemplar-ele | `make clean` |
| `tempo-data` | trace-urile, WAL-ul și datele metrics-generator | `make clean` |
| `grafana-data` | setările Grafana (dashboard-ul vine din fișiere) | `make clean` |

| Port pe `127.0.0.1` | Componentă |
|---|---|
| 3000 | Grafana |
| 9090 | Prometheus |
| 9093 | Alertmanager |
| 3200 | Tempo (API de interogare) |
| 18081 | orders |
| 18082 | payments |

Portul OTLP al lui Tempo (4318) nu e expus pe host: îl folosesc doar serviciile, în rețeaua Compose.

## 6. Ce nu e în PoC, intenționat

- **Loki + Alloy:** logurile sunt deja JSON și au `traceId`, dar nu le colectează nimeni. E pasul următor: logurile centralizate și legătura automată log ↔ trace în Grafana.
- **OpenTelemetry Collector:** serviciile trimit direct în Tempo. Un Collector ar aduce tail sampling (păstrezi toate erorile și doar o parte din rest), filtrare și posibilitatea de a schimba backend-ul fără să atingi aplicațiile.
- **Gateway sau ingress:** SLO-urile se măsoară în servicii, nu la intrarea în sistem. Cazul serviciului căzut e acoperit parțial de `ServiceDown`.
- **Notificări reale:** receiverele din Alertmanager sunt goale.
- **Manifeste pentru OpenShift sau Kubernetes:** amânate. Echivalențele sunt în secțiunea finală din [README.md](README.md#de-la-demo-la-openshift--kubernetes).
