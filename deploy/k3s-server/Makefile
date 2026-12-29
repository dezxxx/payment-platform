# Operations of the k3s server. Run from deploy/k3s-server: make <target>; list: make help.
# Every target is a command first run by hand; *-deploy targets are short pipelines: apply, wait, look.
# Machine data (server address, SSH user) lives in local.mk, which is not in Git: copy local.mk.example.

-include local.mk

NS_WEB     := lab
NS_INGRESS := nginx-ingress
RELEASE    := nginx-ingress
CHART      := charts/nginx-ingress
VALUES     := manifests/ingress/nginx-ingress-values.yaml
NS_ARGOCD  := argocd
ARGOCD     := argocd
ARGO_CHART := charts/argo-cd
ARGO_VALUES := manifests/argocd/argocd-values.yaml
ARGO_APPS  := manifests/argocd/web-application.yaml
NS_SEALED  := kube-system
SEALED     := sealed-secrets
SEALED_CHART := charts/sealed-secrets
SEALED_VALUES := manifests/sealed-secrets/sealed-secrets-values.yaml
SEALED_CERT := manifests/sealed-secrets/sealed-secrets-cert.pem
WEB        := manifests/web
SERVER     := http://$(SERVER_IP)/
SSH_HOST   := $(SSH_USER)@$(SERVER_IP)

# From PowerShell or an IDE, make (32-bit) runs recipes through cmd, and Windows shows a 32-bit process
# SysWOW64 instead of System32, where there is no ssh.exe; Sysnative is the way to the real System32.
# From Git Bash (MSYSTEM is set) recipes run through a 64-bit sh: plain ssh from PATH.
ifdef MSYSTEM
SSH := ssh
else
SSH := C:/Windows/Sysnative/OpenSSH/ssh.exe
endif

# Git Bash turns Linux paths in arguments of Windows programs into Windows paths:
# /etc/nginx becomes D:/Program Files/Git/etc/nginx before kubectl exec sends it into the pod. This turns it off;
# under cmd nothing reads the variable.
export MSYS_NO_PATHCONV := 1

.PHONY: help nodes web-build web-apply web-status web-deploy web-history web-undo web-undo-to web-logs \
        ingress-template ingress-upgrade ingress-status ingress-deploy ingress-history ingress-rollback \
        ingress-conf ingress-upstream ingress-logs \
        argocd-template argocd-deploy argocd-status argocd-history argocd-rollback argocd-ui argocd-password argocd-app-apply \
        sealed-secrets-template sealed-secrets-deploy sealed-secrets-status sealed-secrets-backup sealed-secrets-cert \
        deploy-all check ssh htop top server-health server-pods k3s-logs firewall poweroff need-server

help:
	@echo Run from deploy/k3s-server: cd there once, then make target
	@echo nodes            - cluster nodes: get nodes -o wide
	@echo web-build        - show site YAML, send nothing: kustomize
	@echo web-apply        - apply folder manifests/web
	@echo web-status       - rollout status + ReplicaSets by time + site pods
	@echo web-deploy       - pipeline: apply, then rollout status, then ReplicaSets, then pods
	@echo web-history      - site revisions with change-cause
	@echo web-undo         - STEP BACK: previous revision, then status, then history. Files stay newer: fix them, then web-deploy
	@echo web-undo-to      - to any revision: make web-undo-to REV=5. Files stay newer: fix them, then web-deploy
	@echo web-logs         - request log of the site pods, each line with its pod: who answered
	@echo ingress-template - show controller manifests, send nothing: helm template
	@echo ingress-upgrade  - install or upgrade the controller with our values: helm upgrade --install
	@echo ingress-status   - Helm release + controller pod and Service
	@echo ingress-deploy   - pipeline: helm upgrade --install, then rollout status, then pods, then Service
	@echo ingress-history  - Helm release versions of the controller
	@echo ingress-rollback - controller back to previous Helm version, or REV=1. Values file stays newer: fix it, then ingress-deploy
	@echo ingress-conf     - config files the controller wrote for its nginx
	@echo ingress-upstream - the load balancer: pod IPs and the method the controller balances with
	@echo ingress-logs     - last 20 lines of the controller log: requests from outside, reloads, errors
	@echo argocd-template  - show Argo CD manifests, send nothing: helm template
	@echo argocd-deploy    - pipeline: helm upgrade --install, then wait for Deployments and the controller StatefulSet, then pods
	@echo argocd-status    - Helm release + Argo CD pods and Services
	@echo argocd-history   - Helm release versions of Argo CD
	@echo argocd-rollback  - Argo CD back to previous Helm version, or REV=1. Values file stays newer: fix it, then argocd-deploy
	@echo argocd-ui        - web UI on https://localhost:8080 through port-forward: keep this terminal open, Ctrl+C to close
	@echo argocd-password  - password of the admin user, generated at install
	@echo argocd-app-apply - hand the Applications to Argo CD, once: then Git main is what runs. Lists them with sync and health
	@echo sealed-secrets-template - show Sealed Secrets manifests, send nothing: helm template
	@echo sealed-secrets-deploy - pipeline: helm upgrade --install into kube-system, then rollout status, then the pod
	@echo sealed-secrets-status - Helm release, controller pod, its key Secrets: names only
	@echo sealed-secrets-backup - private keys into SEALED_BACKUP_DIR from local.mk, outside Git, again after each key renewal every 30 days
	@echo sealed-secrets-cert - public certificate into manifests/sealed-secrets: kubeseal encrypts with it without the cluster
	@echo deploy-all       - whole cluster in order: ingress-deploy, then web-deploy. For an empty cluster too
	@echo check            - request from outside: curl to port 80
	@echo --- server, over ssh ---
	@echo ssh              - log in to the server: exit to leave
	@echo htop             - processes, F5 tree, q to quit
	@echo top              - processes, short view, q to quit
	@echo server-health    - uptime/load, memory, disk, k3s active
	@echo server-pods      - process tree of pods: shim, then pause, then nginx
	@echo k3s-logs         - last 50 lines of the k3s journal
	@echo firewall         - ufw rules
	@echo poweroff         - shut the server down

need-server:
	$(if $(SERVER_IP),,$(error SERVER_IP is not set: copy local.mk.example to local.mk))
	$(if $(SSH_USER),,$(error SSH_USER is not set: copy local.mk.example to local.mk))

nodes:
	kubectl get nodes -o wide

# --- Site web (namespace lab) ---
web-build:
	kubectl kustomize $(WEB)

web-apply:
	kubectl apply -k $(WEB)

web-status:
	kubectl rollout status deploy/web -n $(NS_WEB)
	kubectl get rs -n $(NS_WEB) --sort-by=.metadata.creationTimestamp
	kubectl get pods -n $(NS_WEB) -o wide

web-deploy:
	kubectl apply -k $(WEB)
	kubectl rollout status deploy/web -n $(NS_WEB)
	kubectl get rs -n $(NS_WEB) --sort-by=.metadata.creationTimestamp
	kubectl get pods -n $(NS_WEB) -o wide

web-history:
	kubectl rollout history deploy/web -n $(NS_WEB)

# Undo takes the pod template of an older ReplicaSet; the files stay newer and the next web-deploy brings them back.
web-undo:
	kubectl rollout undo deploy/web -n $(NS_WEB)
	kubectl rollout status deploy/web -n $(NS_WEB)
	kubectl rollout history deploy/web -n $(NS_WEB)

web-undo-to:
	$(if $(REV),,$(error REV is not set, e.g. make web-undo-to REV=5))
	kubectl rollout undo deploy/web -n $(NS_WEB) --to-revision=$(REV)
	kubectl rollout status deploy/web -n $(NS_WEB)
	kubectl rollout history deploy/web -n $(NS_WEB)

web-logs:
	kubectl logs -n $(NS_WEB) -l app.kubernetes.io/name=web --prefix --tail=5

# --- Ingress Controller (namespace nginx-ingress) ---
ingress-template:
	helm template $(RELEASE) $(CHART) -n $(NS_INGRESS) -f $(VALUES)

ingress-upgrade:
	helm upgrade --install $(RELEASE) $(CHART) -n $(NS_INGRESS) --create-namespace -f $(VALUES)

ingress-status:
	helm list -n $(NS_INGRESS)
	kubectl get pods -n $(NS_INGRESS) -o wide
	kubectl get svc -n $(NS_INGRESS)

ingress-deploy:
	helm upgrade --install $(RELEASE) $(CHART) -n $(NS_INGRESS) --create-namespace -f $(VALUES)
	kubectl rollout status deploy/$(RELEASE)-controller -n $(NS_INGRESS)
	kubectl get pods -n $(NS_INGRESS) -o wide
	kubectl get svc -n $(NS_INGRESS)

# Helm release revisions, not Deployment revisions.
ingress-history:
	helm history $(RELEASE) -n $(NS_INGRESS)

ingress-rollback:
	helm rollback $(RELEASE) $(REV) -n $(NS_INGRESS)
	kubectl rollout status deploy/$(RELEASE)-controller -n $(NS_INGRESS)
	helm history $(RELEASE) -n $(NS_INGRESS)

# The controller writes these files itself from the Ingress rules and the ready pods (EndpointSlice).
ingress-conf:
	kubectl exec -n $(NS_INGRESS) deploy/$(RELEASE)-controller -- ls /etc/nginx/conf.d

ingress-upstream:
	kubectl exec -n $(NS_INGRESS) deploy/$(RELEASE)-controller -- grep -rn -A6 upstream /etc/nginx/conf.d

ingress-logs:
	kubectl logs -n $(NS_INGRESS) deploy/$(RELEASE)-controller --tail=20

# --- Argo CD (namespace argocd) ---
argocd-template:
	helm template $(ARGOCD) $(ARGO_CHART) -n $(NS_ARGOCD) -f $(ARGO_VALUES)

# The application controller is a StatefulSet, the rest are Deployments. Pods are not waited by label:
# the redis-secret-init Job pod stays Completed and never becomes Ready.
argocd-deploy:
	helm upgrade --install $(ARGOCD) $(ARGO_CHART) -n $(NS_ARGOCD) --create-namespace -f $(ARGO_VALUES)
	kubectl wait deploy -n $(NS_ARGOCD) --all --for=condition=Available --timeout=300s
	kubectl rollout status statefulset/$(ARGOCD)-application-controller -n $(NS_ARGOCD)
	kubectl get pods -n $(NS_ARGOCD) -o wide

argocd-status:
	helm list -n $(NS_ARGOCD)
	kubectl get pods -n $(NS_ARGOCD) -o wide
	kubectl get svc -n $(NS_ARGOCD)

argocd-history:
	helm history $(ARGOCD) -n $(NS_ARGOCD)

argocd-rollback:
	helm rollback $(ARGOCD) $(REV) -n $(NS_ARGOCD)
	kubectl wait deploy -n $(NS_ARGOCD) --all --for=condition=Available --timeout=300s
	kubectl rollout status statefulset/$(ARGOCD)-application-controller -n $(NS_ARGOCD)
	helm history $(ARGOCD) -n $(NS_ARGOCD)

# argocd-server is ClusterIP only: a tunnel from the workstation through the API server. Runs until Ctrl+C.
# The certificate is self-signed by Argo CD: the browser warns once.
argocd-ui:
	kubectl port-forward svc/$(ARGOCD)-server -n $(NS_ARGOCD) 8080:443

# Secret values are base64; the go-template decodes it, println puts the password on its own line.
# Delete the Secret once the password is changed.
argocd-password:
	kubectl get secret argocd-initial-admin-secret -n $(NS_ARGOCD) -o go-template="{{println (.data.password | base64decode)}}"

# Once applied, Argo CD keeps the site equal to Git main by itself; this is not run on every change.
argocd-app-apply:
	kubectl apply -f $(ARGO_APPS)
	kubectl get applications -n $(NS_ARGOCD)

# --- Sealed Secrets (namespace kube-system) ---
sealed-secrets-template:
	helm template $(SEALED) $(SEALED_CHART) -n $(NS_SEALED) -f $(SEALED_VALUES)

# The CRD SealedSecret is in the chart folder crds: Helm installs it, helm template does not show it.
sealed-secrets-deploy:
	helm upgrade --install $(SEALED) $(SEALED_CHART) -n $(NS_SEALED) -f $(SEALED_VALUES)
	kubectl rollout status deploy/sealed-secrets-controller -n $(NS_SEALED)
	kubectl get pods -n $(NS_SEALED) -l app.kubernetes.io/name=sealed-secrets -o wide

# The key Secrets hold the private key: names and age only, never -o yaml here.
sealed-secrets-status:
	helm list -n $(NS_SEALED)
	kubectl get pods -n $(NS_SEALED) -l app.kubernetes.io/name=sealed-secrets -o wide
	kubectl get secret -n $(NS_SEALED) -l sealedsecrets.bitnami.com/sealed-secrets-key

# Old keys stay in the cluster, so the newest backup holds all of them: one file, overwritten.
# The folder must exist; the file holds private keys: never into Git, never on the server only.
sealed-secrets-backup:
	$(if $(SEALED_BACKUP_DIR),,$(error SEALED_BACKUP_DIR is not set: copy local.mk.example to local.mk))
	kubectl get secret -n $(NS_SEALED) -l sealedsecrets.bitnami.com/sealed-secrets-key -o yaml > "$(SEALED_BACKUP_DIR)/sealed-secrets-keys.yaml"
	kubectl get secret -n $(NS_SEALED) -l sealedsecrets.bitnami.com/sealed-secrets-key

# The certificate of the newest key; public, safe in Git. Refresh after each key renewal.
sealed-secrets-cert:
	kubeseal --fetch-cert > $(SEALED_CERT)

# The controller first: the site Ingress needs its IngressClass nginx.
deploy-all: ingress-deploy web-deploy

# --- From outside ---
check: need-server
	curl.exe -s $(SERVER)

# --- The server itself, over SSH with a key ---
# -t gives a terminal: htop and top need one to draw, sudo needs one to ask a password.
ssh: need-server
	$(SSH) $(SSH_HOST)

htop: need-server
	$(SSH) -t $(SSH_HOST) htop

top: need-server
	$(SSH) -t $(SSH_HOST) top

server-health: need-server
	$(SSH) $(SSH_HOST) "uptime && free -h && df -h / && systemctl is-active k3s"

server-pods: need-server
	$(SSH) $(SSH_HOST) "ps -ef --forest | grep -E 'containerd-shim|pause|nginx' | grep -v grep"

k3s-logs: need-server
	$(SSH) -t $(SSH_HOST) "sudo journalctl -u k3s -n 50 --no-pager"

firewall: need-server
	$(SSH) -t $(SSH_HOST) "sudo ufw status numbered"

poweroff: need-server
	$(SSH) -t $(SSH_HOST) "sudo poweroff"
