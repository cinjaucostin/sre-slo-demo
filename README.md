# Demo SRE: SLI/SLO pentru microservicii Spring Boot

Un mediu local complet, pornit cu Docker Compose, în care poți vedea cum funcționează SLI-urile, SLO-urile, error budget-ul și alertele pe burn rate, plus **tracing distribuit** cu Tempo pentru investigarea problemelor. Pentru a strica serviciile la comandă există un endpoint de chaos.

Ce face fiecare componentă (rol, de unde ia datele, ce face cu ele, cine le consumă) e descris în [ARCHITECTURE.md](ARCHITECTURE.md).

```
            k6 (20 req/s)
                 │
                 ▼
┌──────────────────────────┐  POST /payments  ┌──────────────────────────┐
│ orders (Spring Boot)     │ ───────────────► │ payments (Spring Boot)   │
│ GET  /orders/{id}        │                  │ POST /payments           │
│ POST /orders             │                  │                          │
└────────────▲─────────────┘                  └────────────▲─────────────┘
             │      scrape /actuator/prometheus, la 15s    │
             └──────────────────────┬──────────────────────┘
                         ┌──────────┴──────────┐
                         │ Prometheus          │ ◄── reguli generate de Sloth
                         └──┬───────────────▲──┘     din observability/sloth/
                   alerte   │               │ PromQL
                            ▼               │
                 ┌──────────────┐   ┌───────┴──────┐
                 │ Alertmanager │   │ Grafana      │
                 └──────────────┘   └──────────────┘
```

Pe lângă metrici, ambele servicii trimit **span-uri** în Tempo (detalii în [Tracing cu Tempo](#tracing-cu-tempo)).

## Ce îți trebuie

- **Docker Desktop**, pornit
- `make` și `curl` (vin cu macOS)

Nu ai nevoie de Java sau Maven local: serviciile se compilează în Docker.

## Pornire

```bash
make up
```

Primul build durează câteva minute, pentru că descarcă dependențele Maven. După aproximativ un minut apar date în:

| Ce | Unde |
|---|---|
| **Grafana**, dashboard-ul SLO | http://localhost:3000 |
| Prometheus | http://localhost:9090 |
| Alertmanager | http://localhost:9093 |
| Tempo (API, folosit de Grafana) | http://localhost:3200 |
| orders | http://localhost:18081 |
| payments | http://localhost:18082 |

Grafana se deschide direct pe dashboard-ul **SLO – orders & payments**, fără login (doar pentru demo).

## SLO-urile definite

| Serviciu | SLO | Obiectiv | Ce înseamnă „rău” |
|---|---|---|---|
| orders | `requests-availability` | 99.9% | răspuns 5xx |
| orders | `requests-latency` | 99% | răspuns în mai mult de 300ms |
| payments | `requests-availability` | 99.9% | răspuns 5xx |

Toate au fereastra de 30 de zile. Request-urile către `/actuator/**` nu se numără.

## Experimente

### 1. Erori în payments, cu propagare în orders

```bash
make errors SERVICE=payments RATE=0.2
```

20% din plăți eșuează cu 500. `POST /orders` apelează payments, deci aceste erori apar în orders ca **502**. Ambele SLO-uri de disponibilitate încep să-și consume budget-ul:

- **payments:** ~20% erori → burn rate ~200×
- **orders:** ~5% erori (doar POST-urile, adică un sfert din trafic) → burn rate ~50×

În ~1 minut apar alertele în Alertmanager, ambele cu severitate `critical` (page), împreună cu cele `warning` (ticket). În testare au apărut după 51s.

### 2. Latență în payments

```bash
make latency SERVICE=payments MS=800
```

Plățile durează ~800ms. Nu e nicio eroare, dar `POST /orders` trece de pragul de 300ms, adică un sfert din traficul orders. **SLO-ul de latență al orders** arde cu ~25× (25% lente, la un budget de 1%), iar cel de disponibilitate rămâne neatins.

```bash
make latency SERVICE=payments MS=3000
```

Peste 2 secunde, orders renunță: are timeout de 2s către payments și răspunde cu **504**. Latența din payments a devenit eroare de disponibilitate în orders.

### 3. Serviciu oprit

```bash
docker compose stop payments
```

După ~1 minut se declanșează alerta `ServiceDown`, din metrica `up`. Payments nu mai raportează metrici, deci SLI-ul lui nu vede căderea. Orders o vede: răspunde cu **503** la fiecare comandă (în primele secunde poate fi 504, pe timeout-ul de conectare de 1s).

```bash
docker compose start payments
```

### Revenire la normal

```bash
make chaos-off
```

Alte comenzi utile: `make chaos-status`, `make logs` (loguri JSON în format ECS) și `make help`.

De știut despre chaos:

- `make errors` și `make latency` **se înlocuiesc** una pe alta: fiecare setează ambele valori. Pentru erori și latență în același timp, apelează direct endpoint-ul:
  ```bash
  curl -X POST localhost:18082/actuator/chaos -H 'Content-Type: application/json' -d '{"errorRate": 0.1, "latencyMs": 500}'
  ```
- Starea de chaos e ținută **doar în memorie**: se pierde când containerul repornește.
- Valorile invalide (`errorRate` în afara intervalului 0–1, `latencyMs` negativ) primesc 400, cu motivul în răspuns.

### Cât rămân alertele active după rezolvare

După `make chaos-off`, alertele **nu dispar imediat**, și e intenționat. Fiecare alertă are două perechi de ferestre și se declanșează dacă **oricare** pereche e peste prag:

| Alertă | Pereche rapidă | Pereche lentă | Rămâne activă după rezolvare |
|---|---|---|---|
| page (`critical`) | 5m + 1h, la 14.4× | 30m + 6h, la 6× | cel mult ~30 min (în testare: 18–29 min) |
| ticket (`warning`) | 2h + 1d, la 3× | 6h + 3d, la 1× | de la zeci de minute la ore, după cât de mare a fost incidentul (în testare: ~50 min) |

Perechea rapidă se oprește în ~5 minute, dar perechea lentă ține alerta activă cât timp incidentul se află încă în fereastra ei scurtă. Alerta „ticket” se poate opri înainte să iasă incidentul din fereastră: traficul sănătos care se adună coboară raportul sub prag.

## Cum citești dashboard-ul

- **Error budget rămas:** 100% înseamnă neatins, 0% înseamnă consumat, iar o valoare negativă înseamnă SLO încălcat pe perioada curentă.
- **Burn rate:** 1× consumă budget-ul exact în 30 de zile. 14.4× îl consumă în ~2 zile, iar acela e pragul pentru alerta „page”.
- **Burn rate pe ferestre:** compară fereastra scurtă (5m) cu cele lungi (1h, 6h). Într-o pereche, alerta cere ca **ambele** ferestre, scurtă și lungă, să depășească pragul. Fereastra lungă evită alertele pe vârfuri scurte; fereastra scurtă oprește perechea repede după rezolvare.

> ⚠️ **Pe un stack proaspăt pornit, cifrele pe 30 de zile sunt exagerate.** Fereastra de 30 de zile conține de fapt doar câteva minute de date. Câteva minute cu 20% erori pot duce „budget-ul rămas” la -3000%. Într-un sistem real, cu 30 de zile de istoric, același incident ar consuma doar câteva procente. Burn rate-ul (5m, 1h) e corect din primul minut.

## Tracing cu Tempo

Fiecare request primește un **trace**: drumul lui complet prin servicii, împărțit în **span-uri** (operații cu durată și status). Un `POST /orders` arată așa:

```
orders    SERVER  POST /orders        88ms   ERROR  502
orders    CLIENT  POST → payments     75ms   ERROR  500   + excepția, cu stack trace
payments  SERVER  POST /payments      67ms   ERROR  500   ChaosException
```

```
orders ────┐                                   ┌── citite de Grafana (trace după ID, TraceQL)
           ├── span-uri (OTLP, push) ──► Tempo ┤
payments ──┘                                   └──► Prometheus: metrici din span-uri
                                                    (harta serviciilor, remote write)
```

orders adaugă header-ul `traceparent` când apelează payments, așa că span-urile ambelor servicii ajung în **același trace**.

Cum ajungi la un trace, în Grafana:

| De unde | Cum |
|---|---|
| **Graficul de latență** (rândul RED) | Punctele de pe „Latență p99” sunt *exemplars*: request-uri reale. Hover → **Query with Tempo**. |
| **Rândul „Trace-uri (Tempo)”** | Tabelele „Trace-uri cu erori” și „Request-uri lente”: click pe Trace ID. Alături, harta serviciilor. |
| **Explore → Tempo** | Căutare după Trace ID sau cu TraceQL, de exemplu `{ resource.service.name = "payments" && status = error }` |
| **Logurile** (`make logs`) | Fiecare linie are `traceId` și `spanId`; copiezi `traceId` în Explore → Tempo → Trace ID. Legătura automată log ↔ trace vine odată cu Loki. |

Ce se vede în experimente:

- **Erori în payments (experimentul 1):** toate cele trei span-uri sunt roșii, iar span-ul din payments are excepția `ChaosException`. Vezi direct unde a pornit eroarea, fără să deduci din grafice.
- **800ms latență (experimentul 2):** din ~710ms ale request-ului, ~700ms sunt în span-ul din payments. Orders nu are nicio vină.
- **3000ms latență:** orders renunță după 2s și răspunde 504, dar span-ul din payments continuă până la ~3.4s și se termină cu **200**. Plata a fost procesată, deși clientul a primit eroare. Genul acesta de problemă (aici: posibilă plată dublă la retry) se vede doar în trace-uri.

De știut:

- **Sampling 100%** (`management.tracing.sampling.probability: 1.0`), doar pentru demo. În producție se păstrează de obicei 5–10% din trace-uri; metricile și SLO-urile numără în continuare 100% din request-uri.
- Span-urile pentru `/actuator/**` (health-check-uri, scrape-uri) **nu sunt trimise** în Tempo (`TracingConfig.java`).
- Harta serviciilor vine din metricile pe care Tempo le calculează din span-uri și le scrie în Prometheus (`traces_service_graph_*`, `traces_spanmetrics_*`). **Nu le folosi pentru SLO-uri**: cu sampling, ar reflecta doar trace-urile păstrate.
- În logurile Tempo apar periodic mesaje `error calling scheduler ... no jobs found`: sunt normale în modul monolitic, când nu există blocuri de compactat.

## Structura proiectului

```
.
├── ARCHITECTURE.md                       # componentele și fluxul datelor, pe larg
├── docker-compose.yml
├── Makefile
├── load/load.js                          # k6: 15 GET + 5 POST pe secundă către orders
├── services/
│   ├── orders/                           # Spring Boot 4.2, Java 25
│   └── payments/
└── observability/
    ├── sloth/                            # ✏️  SLO-urile: SURSA DE ADEVĂR
    │   ├── orders.yaml
    │   └── payments.yaml
    ├── prometheus/
    │   ├── prometheus.yml                # scrape la 15s, retenție 35 de zile
    │   └── rules/
    │       ├── sloth-orders.yml          # 🤖 generat de `make slo`, nu edita
    │       ├── sloth-payments.yml        # 🤖 generat de `make slo`, nu edita
    │       └── targets.yml               # alerta ServiceDown, scrisă de mână
    ├── alertmanager/alertmanager.yml     # rute: critical → pager, warning → ticket
    ├── tempo/tempo.yaml                  # Tempo monolitic: OTLP pe 4318, stocare locală
    └── grafana/
        ├── provisioning/                 # datasource-uri (Prometheus, Alertmanager, Tempo)
        └── dashboards/slo-overview.json
```

## Ce e important în cod

**Instrumentarea** (`services/*/src/main/resources/application.yml`):

- `percentiles-histogram` + `slo: 100ms,300ms,500ms,1s` creează bucket-uri exacte pe pragurile de latență. Fără ele, „% sub 300ms” ar fi aproximativ.
- `management.metrics.tags.application` pune eticheta `application` pe toate metricile.
- `logging.structured.format.console: ecs` produce loguri JSON, gata pentru Loki. Cu tracing activ, fiecare linie are și `traceId`/`spanId`.

**Tracing** (`pom.xml` + `application.yml`):

- O singură dependență: `spring-boot-starter-opentelemetry`. Micrometer creează span-urile din aceleași observații din care ies metricile; OpenTelemetry le exportă prin OTLP la `OTLP_TRACES_ENDPOINT`.
- `management.otlp.metrics.export.enabled: false`: starter-ul ar trimite și metricile prin OTLP; le lăsăm pe Prometheus.
- Propagarea către payments (header-ul `traceparent`) e automată, pentru că `RestClient`-ul e construit din `RestClient.Builder`-ul injectat de Spring (`OrdersApplication.java`). Un `RestClient.builder()` creat de mână ar rupe trace-ul între servicii.

**Erorile ies ca 5xx** (`ErrorHandling.java`): fiecare excepție a serverului e transformată explicit:

| Situație | Răspuns orders |
|---|---|
| eroare internă (chaos) | 500 |
| payments a răspuns cu eroare | 502 |
| payments indisponibil | 503 |
| payments nu a răspuns în 2s | 504 |

Dacă am întoarce `200 {"status":"FAILED"}`, Micrometer ar număra request-ul ca succes și SLI-ul ar minți.

Fiecare handler apelează și `observation.error(e)` pe observația request-ului curent. O excepție tratată cu `@ExceptionHandler` nu mai e văzută de Spring ca eroare: fără acest apel, span-ul ar rămâne „OK” în Tempo deși răspunsul e 5xx (căutarea `status = error` l-ar rata), iar eticheta `exception` din metrici ar fi `none`. `context.setError(e)` nu ajunge: actualizează etichetele, dar nu și statusul span-ului.

Handler-ul prinde `RestClientException`, clasa de bază, și caută timeout-ul în lanțul de cauze. Nu e suficient să prinzi doar `ResourceAccessException`: în Spring 7, un timeout la citirea răspunsului poate ajunge împachetat într-un `RestClientException` generic. În testare, asta producea 500 în loc de 504 și o eroare netratată în log.

**Chaos-ul e sub `/actuator/chaos`** (`ChaosEndpoint.java`), intenționat: SLI-urile exclud `/actuator/**`, deci comenzile de chaos nu se numără în SLO.

**`or vector(0)` în SLI-urile de disponibilitate** (`observability/sloth/*.yaml`): cât timp nu există nicio eroare, seria `outcome="SERVER_ERROR"` lipsește complet. Fără `or vector(0)`, raportul erori/total ar fi „fără date” în loc de 0, iar dashboard-ul și alertele n-ar funcționa pe un serviciu sănătos.

## Modificarea SLO-urilor

1. Editează `observability/sloth/<serviciu>.yaml`.
2. Rulează:
   ```bash
   make slo
   ```
   Regulile din `observability/prometheus/rules/` se regenerează, iar Prometheus le reîncarcă fără restart.

Dashboard-ul descoperă automat SLO-urile noi, prin metrica `sloth_slo_info`.

## Oprire

```bash
make down
```

Pentru a șterge și datele (Prometheus, Tempo, Grafana):

```bash
make clean
```

## De la demo la OpenShift / Kubernetes

| Aici (Docker Compose) | În cluster |
|---|---|
| `scrape_configs` în `prometheus.yml` | un `ServiceMonitor` per serviciu |
| `rules/sloth-*.yml` | același conținut, într-un `PrometheusRule` |
| `--storage.tsdb.retention.time=35d` | `user-workload-monitoring-config` (OpenShift) sau `values.yaml` (kube-prometheus-stack) |
| Grafana din compose | Grafana Operator, conectat la Thanos Querier (OpenShift) |
| Tempo din compose | Tempo Operator: `TempoMonolithic` pentru început, `TempoStack` cu object storage la volum mare |
| `OTLP_TRACES_ENDPOINT=http://tempo:4318/v1/traces` | adresa serviciului Tempo (sau a unui OpenTelemetry Collector) din cluster |

Codul serviciilor și spec-urile Sloth rămân **neschimbate**.
