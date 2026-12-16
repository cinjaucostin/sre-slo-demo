# Comenzi pentru demo-ul SRE/SLO. Rulează `make help` pentru listă.

SLOTH_IMAGE ?= ghcr.io/slok/sloth@sha256:3a40c43f585a810badfb6ba5cf6165b84504f98a1e39e8715ad21991ab4e2902
SERVICE     ?= payments
RATE        ?= 0.2
MS          ?= 800

# Porturile locale ale serviciilor (vezi docker-compose.yml)
PORT_orders   = 18081
PORT_payments = 18082
CHAOS_URL     = http://localhost:$(PORT_$(SERVICE))/actuator/chaos

.PHONY: help up down clean slo errors latency check-service chaos-off chaos-status status logs

help: ## Afișează comenzile disponibile
	@grep -E '^[a-z-]+:.*## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*## "}; {printf "  make %-14s %s\n", $$1, $$2}'

up: ## Construiește și pornește tot stack-ul
	docker compose up -d --build
	@echo ""
	@echo "Grafana:      http://localhost:3000"
	@echo "Prometheus:   http://localhost:9090"
	@echo "Alertmanager: http://localhost:9093"

down: ## Oprește stack-ul (păstrează datele)
	docker compose down

clean: ## Oprește stack-ul și șterge datele (Prometheus, Tempo, Grafana)
	docker compose down -v

slo: ## Regenerează regulile SLO din observability/sloth și reîncarcă Prometheus
	@for f in observability/sloth/*.yaml; do \
		name=$$(basename $$f .yaml); \
		echo "Sloth: $$f -> observability/prometheus/rules/sloth-$$name.yml"; \
		docker run --rm -v "$(CURDIR)/observability:/obs" $(SLOTH_IMAGE) \
			generate -i /obs/sloth/$$name.yaml -o /obs/prometheus/rules/sloth-$$name.yml || exit 1; \
	done
	@curl -fs -X POST http://localhost:9090/-/reload && echo "Prometheus reîncărcat" || echo "Prometheus nu rulează; regulile se încarcă la următorul start"

errors: check-service ## Injectează erori: make errors SERVICE=payments RATE=0.2
	@curl -sS --fail-with-body -X POST $(CHAOS_URL) -H 'Content-Type: application/json' \
		-d '{"errorRate": $(RATE), "latencyMs": 0}' && echo

latency: check-service ## Injectează latență: make latency SERVICE=payments MS=800
	@curl -sS --fail-with-body -X POST $(CHAOS_URL) -H 'Content-Type: application/json' \
		-d '{"errorRate": 0, "latencyMs": $(MS)}' && echo

check-service:
	@case "$(SERVICE)" in orders|payments) ;; \
		*) echo "SERVICE trebuie să fie orders sau payments (ai dat: '$(SERVICE)')"; exit 1 ;; esac

chaos-off: ## Oprește chaos pe ambele servicii
	@for p in $(PORT_orders) $(PORT_payments); do \
		curl -fs -X DELETE http://localhost:$$p/actuator/chaos && echo; \
	done

chaos-status: ## Arată starea chaos pe ambele servicii
	@echo "orders:   $$(curl -fs http://localhost:$(PORT_orders)/actuator/chaos)"
	@echo "payments: $$(curl -fs http://localhost:$(PORT_payments)/actuator/chaos)"

status: ## Starea containerelor
	docker compose ps

logs: ## Logurile serviciilor (JSON, format ECS)
	docker compose logs -f orders payments
