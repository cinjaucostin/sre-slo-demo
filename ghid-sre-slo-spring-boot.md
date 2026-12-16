# Ghid: SLI/SLO pentru microservicii Spring Boot cu Prometheus și Grafana

> Rezumatul unei sesiuni de lucru: ce este Grafana, cum implementezi SLI/SLO pe microservicii Java/Spring Boot, rolul logurilor, rularea pe OpenShift, mutarea pe Kubernetes și fluxul datelor de la aplicație la Prometheus.

**Cuprins**

1. Context și decizii
2. Grafana pe scurt
3. Fluxul datelor: cum colectează Prometheus metricile
4. Instrumentarea serviciilor Spring Boot
5. Alegerea SLI-urilor
6. SLO-uri și error budget
7. Alerte pe burn rate (Sloth)
8. Dashboard-uri SLO
9. Capcane frecvente
10. Logurile
11. Rularea pe OpenShift
12. Mutarea pe Kubernetes
13. Structura recomandată a repository-ului
14. Checklist de implementare

---

## 1. Context și decizii

**Situația:** microservicii Java + Spring Boot care rulează pe OpenShift. Clusterul s-ar putea muta mai târziu pe Kubernetes.

**Obiectivul:** practici SRE, adică SLI-uri, SLO-uri, error budget și alertare pe baza lor.

| Subiect | Decizie / recomandare |
|---|---|
| Sursa SLI-urilor | Metrici Micrometer (`http_server_requests_seconds`), nu loguri |
| Colectare | Prometheus, model **pull** (scrape pe `/actuator/prometheus`) |
| Reguli SLO și alerte | Generate cu **Sloth** din spec YAML, nu scrise de mână |
| Alertare | Pe **burn rate** cu mai multe ferestre, nu pe praguri simple |
| Vizualizare | Grafana (sau consola OpenShift, la început) |
| Loguri | JSON structurat + `traceId`, folosite pentru investigare, nu pentru SLO |
| Pe OpenShift | User Workload Monitoring inclus în platformă, cu retenția mărită |
| Portabilitate | Standarde deschise (CRD-uri Prometheus Operator, OTLP, stdout) și manifeste în Git separate de platformă |

---

## 2. Grafana pe scurt

**Grafana** este o platformă open-source (Grafana Labs) pentru vizualizarea și monitorizarea datelor. **Nu stochează date**: se conectează la surse de date și le afișează în dashboard-uri.

**Ce face:**

- **Dashboard-uri** din panouri (time series, stat, gauge, heatmap, tabele, loguri)
- **Alertare** cu notificări pe Slack, email, PagerDuty, Teams, webhook
- **Explore**, pentru interogări ad-hoc
- **Corelare** între metrici, loguri și trace-uri pe același interval de timp

**Surse de date uzuale:**

| Tip | Exemple |
|---|---|
| Metrici | Prometheus, Mimir, InfluxDB, Graphite |
| Loguri | Loki, Elasticsearch, OpenSearch |
| Trace-uri | Tempo, Jaeger, Zipkin |
| SQL | PostgreSQL, MySQL, MS SQL |
| Cloud | CloudWatch, Azure Monitor, Google Cloud Monitoring |

**Stack-ul „LGTM” de la Grafana Labs:** **L**oki (loguri), **G**rafana (vizualizare), **T**empo (trace-uri), **M**imir (metrici). Le completează **Alloy** (agent de colectare, bazat pe OpenTelemetry), **k6** (teste de încărcare) și **Pyroscope** (profiling).

**Cum îl rulezi:**

- **Self-hosted**, gratuit (AGPLv3). Test rapid: `docker run -d -p 3000:3000 grafana/grafana`, apoi `http://localhost:3000` cu `admin`/`admin`.
- **Grafana Cloud**, varianta gestionată, cu plan gratuit.
- **Grafana Enterprise**, pentru companii.

---

## 3. Fluxul datelor: cum colectează Prometheus metricile

Prometheus **trage** metricile (model *pull*). Serviciul Spring nu trimite nimic: ține contoare în memorie și le expune pe un endpoint HTTP. Prometheus le citește periodic. Operația se numește **scrape**.

### Diagrama

```
┌─────────────────────────────────────────┐
│ Pod: orders (Spring Boot)               │
│                                         │
│ (1) request -> Micrometer incrementează │
│     contoarele din memorie              │
│                                         │
│ expune: GET /actuator/prometheus        │
└────────────────────▲────────────────────┘
                     │
                     │ (3) GET /actuator/prometheus, la fiecare 30s
                     │ (4) răspuns: text cu valorile curente
                     │
┌────────────────────┴────────────────────┐                          ┌────────────────┐
│ Prometheus                              │ ──(2) ce pod-uri? ─────► │ Kubernetes API │
│                                         │ ◄─── IP-uri pod-uri ──── │                │
│ (5) stochează în TSDB + etichete        │                          └────────────────┘
│ (6) evaluează recording rules și alerte │
└──────────┬─────────────────────▲────────┘
           │                     │
           │ (7) alerte          │ (8) interogări PromQL, la cerere
           ▼                     │
┌─────────────────────┐   ┌──────┴──────────────┐
│ Alertmanager        │   │ Grafana             │
│ grupează, deduplică │   │ dashboard-uri SLO   │
└──────────┬──────────┘   └─────────────────────┘
           ▼
  Slack / email / PagerDuty
```

Aceeași diagramă în Mermaid, pentru editoarele care o afișează (GitHub, GitLab, VS Code, Obsidian):

```mermaid
flowchart TB
    subgraph POD["Pod: orders (Spring Boot)"]
        MIC["(1) Micrometer<br/>contoare în memorie"]
        END["endpoint<br/>GET /actuator/prometheus"]
        MIC --> END
    end
    K8S["Kubernetes API"]
    PROM["Prometheus<br/>(5) TSDB<br/>(6) recording rules + alerte"]
    AM["Alertmanager"]
    NOTIF["Slack / email / PagerDuty"]
    GRAF["Grafana"]

    PROM -- "(2) ce pod-uri are Service-ul?" --> K8S
    PROM -- "(3) scrape la fiecare 30s<br/>(4) text cu valorile curente" --> END
    PROM -- "(7) alerte" --> AM
    AM --> NOTIF
    GRAF -- "(8) interogări PromQL" --> PROM
```

### Pașii, pe rând

1. **În aplicație.** La fiecare request, Micrometer incrementează contoarele: numărul de request-uri, bucket-urile de latență, suma duratelor. Valorile sunt **cumulative de la pornirea aplicației** și nu pleacă nicăieri.
2. **Descoperirea țintelor.** Prometheus Operator transformă `ServiceMonitor`-ul în configurație de scrape. Prometheus întreabă API-ul Kubernetes ce pod-uri sunt în spatele Service-ului și ține lista actualizată când pod-urile pornesc, mor sau se scalează. Scrape-ul se face **pe fiecare pod direct**, nu prin load balancer-ul Service-ului.
3. **Scrape.** La fiecare interval (de exemplu `interval: 30s`), Prometheus face `GET /actuator/prometheus` pe fiecare pod.
4. **Răspunsul** e text simplu:
   ```
   http_server_requests_seconds_bucket{application="orders",method="GET",status="200",outcome="SUCCESS",uri="/orders/{id}",le="0.3"} 1520
   http_server_requests_seconds_count{application="orders",method="GET",status="200",outcome="SUCCESS",uri="/orders/{id}"} 1600
   http_server_requests_seconds_sum{application="orders",method="GET",status="200",outcome="SUCCESS",uri="/orders/{id}"} 95.3
   ```
   Un `curl` pe acest endpoint e cel mai rapid mod de debugging.
5. **Stocare.** Prometheus adaugă timestamp și etichete de infrastructură (`namespace`, `pod`, `service`, `job`, `instance`) și salvează în TSDB. Pentru fiecare țintă creează automat metrica **`up`**: `1` dacă scrape-ul a reușit, `0` dacă nu.
6. **Reguli.** Independent de scrape, Prometheus evaluează periodic recording rules (generate de Sloth) și regulile de alertă.
7. **Alerte.** Alertele declanșate merg la **Alertmanager**, care le grupează, elimină duplicatele și le trimite mai departe.
8. **Grafana** nu primește și nu stochează nimic. Trimite interogări PromQL la Prometheus când deschizi un dashboard.

### De ce folosim `rate()` peste tot

Contoarele sunt cumulative și **se resetează la 0 la repornirea pod-ului**. `rate(...[5m])` calculează viteza de creștere și tratează automat resetările.

**Regulă:** fereastra din `rate()` trebuie să fie de **cel puțin 4 ori intervalul de scrape**. La un scrape de 30s, minimul e `[2m]`, iar `[5m]` e o alegere sigură.

### Ce înseamnă modelul pull, practic

- **NetworkPolicy.** Dacă namespace-ul are politici de rețea, trebuie permis traficul dinspre namespace-ul Prometheus. Pe OpenShift acela e `openshift-user-workload-monitoring`. Altfel, `up` devine `0`.
- **Portul de management** (`management.server.port`, dacă e separat) trebuie declarat în Service și referit în `ServiceMonitor`.
- **Datele dintre ultimul scrape și căderea pod-ului se pierd.** Sunt cel mult un interval de scrape, deci de obicei nu contează.
- **Metrica `up` e un SLI gratuit.** Dacă toate pod-urile sunt jos, aplicația nu mai raportează nimic. SLI-ul din metricile ei nu vede căderea, dar alerta pe `up == 0` o vede.

### Variante push, pentru cazuri speciale

| Variantă | Când |
|---|---|
| **Pushgateway** | Job-uri scurte (batch, cron) care se termină înainte de un scrape |
| **OTLP push** (`micrometer-registry-otlp`) | Un singur protocol (OpenTelemetry) pentru metrici, loguri și trace-uri. Prometheus poate primi OTLP direct. |
| **Remote write** | Între Prometheus și un storage pe termen lung (Thanos, Mimir, servicii cloud), nu din aplicație |

Pentru microservicii Spring Boot în Kubernetes sau OpenShift, **pull-ul e varianta standard și cea recomandată**.

---

## 4. Instrumentarea serviciilor Spring Boot

**Dependențe** (`pom.xml`):

```xml
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
<dependency>
  <groupId>io.micrometer</groupId>
  <artifactId>micrometer-registry-prometheus</artifactId>
</dependency>
```

**Configurație** (`application.yml`):

```yaml
management:
  endpoints.web.exposure.include: health,prometheus
  metrics:
    tags:
      application: ${spring.application.name}   # filtrare per serviciu
    distribution:
      percentiles-histogram:
        http.server.requests: true
      slo:
        http.server.requests: 100ms,300ms,500ms,1s  # bucket-uri exacte pe pragurile de latență
```

Setarea `slo` adaugă bucket-uri exacte pe pragurile de latență. Fără ea, „procentul de request-uri sub 300ms” ar fi doar aproximativ.

Spring expune automat `http_server_requests_seconds`, cu etichetele `uri`, `method`, `status`, `outcome` și `application`.

---

## 5. Alegerea SLI-urilor

**Disponibilitate:** procentul de request-uri care nu au eșuat din vina serverului.

```promql
sum(rate(http_server_requests_seconds_count{application="orders", uri!~"/actuator.*", outcome!="SERVER_ERROR"}[5m]))
/
sum(rate(http_server_requests_seconds_count{application="orders", uri!~"/actuator.*"}[5m]))
```

**Latență:** procentul de request-uri servite sub prag (aici 300ms).

```promql
sum(rate(http_server_requests_seconds_bucket{application="orders", uri!~"/actuator.*", le="0.3"}[5m]))
/
sum(rate(http_server_requests_seconds_count{application="orders", uri!~"/actuator.*"}[5m]))
```

**Decizii:**

- **4xx-urile se numără ca „bune”.** Sunt greșeala clientului.
- **Exclude `/actuator/**`.** Health check-urile umflă artificial SLI-ul.
- **Endpoint-urile critice** (de exemplu `POST /orders`) pot avea SLO-uri separate, mai stricte.

---

## 6. SLO-uri și error budget

**SLO = SLI + țintă + fereastră de timp.** Exemplu: 99.9% din request-uri reușesc, pe 30 de zile.

| SLO | Error budget / 30 zile |
|---|---|
| 99% | 7h 12min |
| 99.5% | 3h 36min |
| 99.9% | 43 min |
| 99.95% | 21 min |
| 99.99% | 4 min |

**Punct de plecare:** ia ce arată datele din ultimele 2–4 săptămâni și pune SLO-ul puțin sub. Nu începe cu „cinci de 9”: îl vei încălca din prima zi și echipa va începe să ignore alertele.

---

## 7. Alerte pe burn rate (Sloth)

Alertează pe **burn rate**, adică pe cât de repede consumi error budget-ul, nu pe praguri simple. Practica standard din Google SRE Workbook:

| Severitate | Burn rate | Fereastră lungă / scurtă | Ce înseamnă |
|---|---|---|---|
| Page (critic) | 14.4× | 1h / 5m | 2% din budget ars într-o oră |
| Page (critic) | 6× | 6h / 30m | 5% din budget ars în 6 ore |
| Ticket | 1× | 3d / 6h | Pierdere lentă, dar constantă |

**Nu scrie regulile de mână.** **[Sloth](https://sloth.dev)** generează toate recording rules și alertele dintr-un spec scurt:

```yaml
version: "prometheus/v1"
service: "orders"
slos:
  - name: "availability"
    objective: 99.9
    sli:
      events:
        error_query: sum(rate(http_server_requests_seconds_count{application="orders",uri!~"/actuator.*",outcome="SERVER_ERROR"}[{{.window}}]))
        total_query: sum(rate(http_server_requests_seconds_count{application="orders",uri!~"/actuator.*"}[{{.window}}]))
    alerting:
      name: OrdersAvailabilityBurn
      page_alert:   { labels: { severity: critical } }
      ticket_alert: { labels: { severity: warning } }
```

**Alternative:** **Pyrra** (are și interfață web proprie) și **Grafana SLO** (doar în Grafana Cloud).

---

## 8. Dashboard-uri SLO

Pentru fiecare serviciu, un dashboard SLO bun conține:

1. **SLI-ul curent** față de țintă, ca panou *Stat* verde sau roșu
2. **Error budget rămas**, în % și în minute
3. **Burn rate în timp**, cu linii de prag la 1×, 6× și 14.4×
4. **Consumul de budget** pe fereastra de 30 de zile

Sloth are dashboard-uri gata făcute pentru Grafana, bune ca punct de plecare.

---

## 9. Capcane frecvente

- **Unde măsori.** Metricile din serviciu nu văd request-urile care nu ajung la el (timeout la gateway, pod căzut). SLO-urile pentru utilizatori se măsoară cel mai bine la API Gateway sau ingress. Metricile din servicii rămân pentru diagnostic.
- **Cardinalitate.** URI-urile cu ID-uri (`/orders/123`) devin serii separate. Spring folosește de obicei template-ul (`/orders/{id}`), dar verifică.
- **Trafic mic.** O eroare la 10 request-uri înseamnă 90% disponibilitate. Completează cu synthetic monitoring (de exemplu Blackbox Exporter).
- **Codurile HTTP greșite.** O excepție prinsă care întoarce `200 OK` cu `{"error": ...}` se numără ca **succes**. O eroare internă întoarsă ca `400` nu intră în error budget. Verifică `@ControllerAdvice` și handlerele de excepții: erorile serverului trebuie să iasă ca `5xx`.
- **Debugging.** Adaugă Micrometer Tracing + OpenTelemetry + Tempo. Cu *exemplars* sari din grafic direct la trace-ul unui request lent.

---

## 10. Logurile

**Pentru SLO-uri în sine, logurile nu contează.** SLI-urile vin din metrici, pe care Micrometer le numără indiferent cum loghezi.

**Pentru investigare, contează mult.** Alerta îți spune **că** ceva e stricat. Logurile și trace-urile îți spun **ce** anume.

### Loguri structurate (JSON)

Din Spring Boot 3.4 ai suport nativ:

```yaml
logging:
  structured:
    format:
      console: ecs   # sau logstash / gelf
```

Interogare în Loki:

```logql
{app="orders"} | json | level="ERROR" | logger_name=~".*PaymentClient.*"
```

### `traceId` în fiecare linie de log

Cu Micrometer Tracing (`micrometer-tracing-bridge-otel`), Spring pune automat `traceId` și `spanId` în MDC. În Grafana, un **derived field** pe sursa Loki face din `traceId` un link către Tempo.

**Fluxul de investigare:**

```
Alertă burn rate → grafic latență → exemplar (request lent) → trace în Tempo → logurile exacte ale request-ului
```

### Reguli de bază

| Fă așa | Evită |
|---|---|
| Loghează o eroare **o singură dată**, acolo unde o tratezi | `log.error(e)` urmat de `throw e` (dublează eroarea) |
| `ERROR` doar pentru ce cere atenție | Excepții de business așteptate la `ERROR` |
| Câmpuri contextuale: `orderId`, `customerId` (hash-uit) | Date personale, tokenuri, parole |
| `INFO` pentru evenimente importante | Un log `INFO` per request |

### Etichete în Loki

Ca **etichete**, doar valori cu cardinalitate mică: `app`, `env`, `namespace`, `level`. **Niciodată** `traceId`, `userId` sau `orderId`: acestea rămân în conținutul logului și le filtrezi cu `| json`.

### SLI-uri din loguri

Se poate (`count_over_time` și `rate` în LogQL), dar doar unde **nu ai metrici**: sisteme legacy, access log-uri de la nginx sau de la gateway.

---

## 11. Rularea pe OpenShift

Pe OpenShift **nu instalezi Prometheus și Loki ca pod-uri proprii**: platforma le oferă prin operatori. Fiecare e un mic stack de componente, nu un singur pod.

| Nevoie | Ce oferă OpenShift | Pod-uri |
|---|---|---|
| Metrici | **User Workload Monitoring** (inclus) | `prometheus-user-workload` (2 replici), `thanos-ruler`, `prometheus-operator` în `openshift-user-workload-monitoring` |
| Loguri | **OpenShift Logging** + **Loki Operator** (LokiStack) | distributor, ingester, querier, compactor, gateway etc. + collector Vector pe fiecare nod |
| Trace-uri | Red Hat build of **Tempo** + **OpenTelemetry** | TempoStack + OTel Collector |
| Grafana | **Nu mai e inclus** (scos în 4.11) | Se instalează cu **Grafana Operator** din OperatorHub |

### Activarea User Workload Monitoring (cluster-admin)

```yaml
apiVersion: v1
kind: ConfigMap
metadata:
  name: cluster-monitoring-config
  namespace: openshift-monitoring
data:
  config.yaml: |
    enableUserWorkload: true
```

### `ServiceMonitor` în namespace-ul aplicației

```yaml
apiVersion: monitoring.coreos.com/v1
kind: ServiceMonitor
metadata:
  name: orders
  namespace: my-app
spec:
  selector:
    matchLabels:
      app: orders
  endpoints:
    - port: http                  # numele portului din Service
      path: /actuator/prometheus
      interval: 30s
```

Regulile SLO generate de Sloth se aplică în namespace ca **`PrometheusRule`**. Alertele ajung în Alertmanager-ul din cluster.

### ⚠️ Retenția implicită: 24 de ore

Prometheus-ul pentru user workloads păstrează implicit datele **doar 24h**. Un SLO pe 30 de zile are nevoie de cel puțin 30 de zile de istoric:

```yaml
apiVersion: v1
kind: ConfigMap
metadata:
  name: user-workload-monitoring-config
  namespace: openshift-user-workload-monitoring
data:
  config.yaml: |
    prometheus:
      retention: 35d
      volumeClaimTemplate:
        spec:
          resources:
            requests:
              storage: 50Gi
```

Altă variantă: `remoteWrite` către un storage pe termen lung (Thanos, Mimir).

**De reținut:** regulile dintr-un namespace văd **doar metricile din acel namespace**. Servicii în namespace-uri diferite înseamnă `PrometheusRule`-uri separate.

### Loguri pe OpenShift

LokiStack are nevoie de **object storage** (S3, ODF/NooBaa, Azure Blob), de un collector pe fiecare nod și de o dimensiune aleasă (`1x.demo`, `1x.extra-small`, `1x.small` și așa mai departe). E de obicei o decizie la nivel de cluster, luată de echipa de platformă. Odată instalat, logurile de pe stdout sunt colectate automat.

### Grafana pe OpenShift

Se instalează cu Grafana Operator și se conectează la **Thanos Querier**, prin ServiceAccount cu rolul `cluster-monitoring-view`. Pentru început ajunge consola OpenShift: **Observe → Metrics / Alerts / Dashboards**.

### Ce verifici mai întâi

```bash
oc get pods -n openshift-user-workload-monitoring
```

```bash
oc get csv -A | grep -iE 'loki|logging|tempo|grafana'
```

---

## 12. Mutarea pe Kubernetes

Monitorizarea din OpenShift e construită pe **Prometheus Operator**. `ServiceMonitor` și `PrometheusRule` sunt **aceleași CRD-uri** (`monitoring.coreos.com/v1`) și pe Kubernetes. La mutare, doar instalezi tu stratul de platformă.

| Strat | OpenShift | Kubernetes simplu | Se schimbă? |
|---|---|---|---|
| Codul aplicației | — | — | ❌ Nimic |
| `ServiceMonitor` | — | — | ❌ Identic (eventual o etichetă) |
| Spec Sloth + `PrometheusRule` | — | — | ❌ Identic |
| Dashboard-uri Grafana (JSON) | — | — | ❌ Doar datasource-ul |
| Prometheus + Alertmanager | User Workload Monitoring | **kube-prometheus-stack** (Helm) | ✅ Instalezi tu |
| Loki + collector | OpenShift Logging + LokiStack | **Loki** + **Grafana Alloy** (Helm) | ✅ Instalezi tu |
| Tempo + OTel | Operatori Red Hat | **Tempo** + **OTel Collector** (Helm) | ✅ Instalezi tu |
| Config specific | ConfigMap-uri, `ClusterLogForwarder`, Route | Values Helm, Ingress | ✅ Rescrii |

### kube-prometheus-stack

Un singur chart Helm cu Prometheus Operator, Prometheus, Alertmanager, **Grafana**, node-exporter și kube-state-metrics.

```bash
helm repo add prometheus-community https://prometheus-community.github.io/helm-charts
```

```bash
helm install monitoring prometheus-community/kube-prometheus-stack -n monitoring --create-namespace -f values.yaml
```

```yaml
# values.yaml
prometheus:
  prometheusSpec:
    retention: 35d                                # implicit e 10d, prea puțin pentru SLO pe 30 de zile
    serviceMonitorSelectorNilUsesHelmValues: false
    ruleSelectorNilUsesHelmValues: false
    storageSpec:
      volumeClaimTemplate:
        spec:
          resources:
            requests:
              storage: 50Gi
```

**Capcană:** fără cele două setări `...NilUsesHelmValues: false`, chart-ul preia doar resursele cu eticheta `release: monitoring`. Manifestele aduse din OpenShift ar fi ignorate fără nicio eroare.

### Loguri și trace-uri

- **Loki** din chart-ul `grafana/loki`: mod *single binary* pentru volume mici, object storage pentru producție.
- **Grafana Alloy** ca DaemonSet pentru colectare. Promtail a fost scos din suport. Alternative: Vector, Fluent Bit.
- **Tempo** (`grafana/tempo`) și **OpenTelemetry Collector** (`open-telemetry/opentelemetry-collector`). Aplicațiile trimit tot prin OTLP.

### Variante gestionate în cloud

- **AWS:** Amazon Managed Prometheus + Amazon Managed Grafana
- **Azure:** Azure Monitor managed Prometheus + Azure Managed Grafana
- **GCP:** Managed Service for Prometheus (folosește CRD-ul `PodMonitoring`, nu `ServiceMonitor`)
- **Oriunde:** Grafana Cloud, cu Alloy în cluster

### Principii de portabilitate

1. **Standarde deschise:** endpoint Prometheus, CRD-uri Prometheus Operator, OpenTelemetry, loguri JSON pe stdout.
2. **Nimic specific platformei în codul aplicației.**
3. **Manifeste în Git**, separate pe niveluri (vezi secțiunea 13).
4. **Dashboard-uri exportate ca JSON în Git.**

---

## 13. Structura recomandată a repository-ului

```
observability/
├── app/                          # portabil: nu se schimbă la migrare
│   ├── orders/
│   │   ├── servicemonitor.yaml
│   │   ├── slo-sloth.yaml        # spec-ul Sloth (sursa de adevăr)
│   │   └── prometheusrule.yaml   # generat de Sloth
│   └── dashboards/
│       └── slo-overview.json
└── platform/                     # specific platformei: se rescrie la migrare
    ├── openshift/
    │   ├── cluster-monitoring-config.yaml
    │   └── user-workload-monitoring-config.yaml
    └── k8s/
        └── kube-prometheus-stack-values.yaml
```

Cu această structură, migrarea înseamnă doar înlocuirea folderului `platform/`.

---

## 14. Checklist de implementare

**Aplicație**

- [ ] Adaugă `spring-boot-starter-actuator` și `micrometer-registry-prometheus`
- [ ] Configurează `percentiles-histogram` și bucket-urile `slo` pentru `http.server.requests`
- [ ] Adaugă eticheta `application` pe metrici
- [ ] Verifică dacă erorile serverului ies ca `5xx` (`@ControllerAdvice`)
- [ ] Activează logurile structurate (`logging.structured.format.console`)
- [ ] Adaugă Micrometer Tracing (`traceId` în loguri)

**Platformă (OpenShift)**

- [ ] Activează User Workload Monitoring
- [ ] Mărește retenția la 35 de zile și adaugă storage persistent
- [ ] Permite traficul de scrape în `NetworkPolicy`

**SLO-uri**

- [ ] Creează un `ServiceMonitor` per serviciu
- [ ] Măsoară 2–4 săptămâni înainte de a fixa țintele
- [ ] Scrie spec-urile Sloth (disponibilitate + latență) și generează `PrometheusRule`
- [ ] Configurează rutele din Alertmanager (page vs. ticket)
- [ ] Construiește dashboard-ul SLO (SLI, budget rămas, burn rate)
- [ ] Adaugă o alertă pe `up == 0`

**Mai târziu**

- [ ] Loki pentru loguri, Tempo pentru trace-uri (cu echipa de platformă)
- [ ] Grafana, cu legăturile Loki → Tempo (derived fields) și exemplars
- [ ] SLO-uri măsurate la gateway sau ingress
