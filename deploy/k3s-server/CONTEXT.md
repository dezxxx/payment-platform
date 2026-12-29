# CONTEXT: k3s server

Author: Sergey Zatulsky.

A single physical server running a single-node k3s cluster, with the site `web` published through the
F5 NGINX Ingress Controller. This file is the specification of the environment: with it, the server and
the cluster can be built again from an empty disk. It is written as the work goes; every step is first
done by hand, then recorded here, and its commands go into the `Makefile`.

## 1. Layout of this folder
```
deploy/k3s-server/
├── CONTEXT.md                          this file
├── Makefile                            every operation as a target (make help)
├── local.mk.example                    template of local.mk: server address, SSH user, key backup folder (local.mk is not in Git)
├── images/
│   └── web/                            the site image, built by .github/workflows/web-image.yml
│       ├── Dockerfile                  nginx:1.30.8-alpine + our page and config inside
│       ├── html/index.html             the page
│       └── nginx/default.conf          nginx config of the pods
├── manifests/
│   ├── web/                            the site: kubectl apply -k manifests/web
│   │   ├── kustomization.yaml          resources + the image tag (images:), written by CI
│   │   ├── 00-namespace.yaml           namespace lab
│   │   ├── 01-deployment.yaml          Deployment web, 3 replicas
│   │   ├── 02-service.yaml             Service web, ClusterIP
│   │   └── 03-ingress.yaml             Ingress web: / -> Service web
│   ├── ingress/
│   │   └── nginx-ingress-values.yaml   our overrides of the controller chart
│   ├── argocd/
│   │   ├── argocd-values.yaml          our overrides of the Argo CD chart
│   │   └── web-application.yaml        Application web: Argo CD deploys manifests/web from Git main
│   └── sealed-secrets/
│       ├── sealed-secrets-values.yaml  our overrides of the Sealed Secrets chart
│       └── sealed-secrets-cert.pem     public certificate of the controller: kubeseal encrypts with it
└── charts/
    ├── nginx-ingress/                  F5 NGINX Ingress Controller chart 2.9.2, as pulled, unchanged
    ├── argo-cd/                        Argo CD chart 10.20.14 (Argo CD v3.6.7), as pulled, unchanged
    └── sealed-secrets/                 Sealed Secrets chart 2.22.0 (controller v0.41.2), as pulled, unchanged
```
Placeholders: `<server-ip>` is the server address on the LAN, `<ssh-user>` the login on the server,
`<lan>` the LAN range (a `/24`).

## 2. Server
| What | Value |
|---|---|
| Hardware | mini PC, Intel Core i7-7600U (2 cores / 4 threads), 8 GB RAM, two SSDs |
| OS | Ubuntu Server 26.04.1 LTS, kernel 7.0 |
| Disk | Ubuntu on a 78 GiB ext4 partition plus its own EFI partition, in free space of the 480 GB SSD; Windows on the other SSD and the data partition are not touched |
| Boot | GRUB menu 5 s; the machine also boots Windows, which is the default entry |
| Network | cable, static address `<server-ip>/24` in netplan, outside the router's DHCP range |
| Memory | 7.7 GiB visible after kdump was turned off; swap 4 GiB |

### 2.1 Install
- The ISO is checked against Ubuntu's `SHA256SUMS` before it is written to a USB stick.
- Installed into free space of the 480 GB SSD (80 GiB shrunk off its data partition in Windows), with OpenSSH
  server selected in the installer.
- The first address came from DHCP and changed on every boot from the stick (new DHCP client id), so
  the static address was fixed before k3s: the API server certificate is issued for the node address.

### 2.2 Static address
`/etc/netplan/00-installer-config.yaml` (a copy of the original is kept in `/root`):
```yaml
network:
  version: 2
  ethernets:
    <interface>:
      match:
        macaddress: <mac>
      set-name: <interface>
      dhcp4: false
      dhcp6: true
      addresses: [<server-ip>/24]
      routes:
        - to: default
          via: <router-ip>
      nameservers:
        addresses: [<dns-1>, <dns-2>]
```
DNS servers are written by hand: DHCP used to supply them. cloud-init does not manage the network
(`network: {config: disabled}`), so the file is not overwritten at boot.
Order that keeps the SSH session alive: add the static address next to DHCP → `netplan generate && netplan apply`
→ log in on the new address → only then remove DHCP.
**Why outside the DHCP range:** the router never hands the address to another device; a DHCP reservation was the
alternative, but it depends on the router's settings, the netplan file is part of the server.

### 2.3 SSH by key only
- Workstation: an Ed25519 key pair; the public key is appended to `~/.ssh/authorized_keys` on the server
  (`~/.ssh` mode 700, the file 600).
- `/etc/ssh/sshd_config.d/01-key-only.conf`:
  ```
  PasswordAuthentication no
  KbdInteractiveAuthentication no
  PermitRootLogin no
  ```
  sshd takes the **first** value it reads; `01-` is read before the installer's `50-cloud-init.conf`, which says
  `PasswordAuthentication yes`. Checked with `sshd -t`, `sshd -T | grep -i password`, then `systemctl reload ssh`;
  a password login gets `Permission denied (publickey)`.
- `sudo` without a password for the admin user (`/etc/sudoers.d/90-<ssh-user>-nopasswd`, checked with `visudo -cf`).
  Risk accepted: the workstation key equals root on the server. The password is kept for the local console.

### 2.4 Updates
`apt-get update`, then `apt-get upgrade` non-interactive with `--force-confdef --force-confold` (changed config files
stay ours, the new ones are put next to them), reboot when `/var/run/reboot-required` exists.

### 2.5 Firewall (ufw)
```bash
ufw default deny incoming
ufw default allow outgoing
ufw allow from <lan> to any port 22  proto tcp comment "ssh from LAN"
ufw allow from <lan> to any port 6443 proto tcp comment "k3s api from LAN"
ufw allow from <lan> to any port 80  proto tcp comment "http from LAN"
ufw allow from <lan> to any port 443 proto tcp comment "https from LAN"
ufw allow from 10.42.0.0/16 to any comment "k3s pods"
ufw allow from 10.43.0.0/16 to any comment "k3s services"
ufw --force enable
```
`10.42.0.0/16` and `10.43.0.0/16` are the k3s default pod and Service ranges: without them pods cannot reach
the node (DNS, the API server). Nothing is open to the internet; there is no port forwarding on the router.

### 2.6 Boot and kdump
- GRUB: `GRUB_DEFAULT=saved`, menu 5 s, Windows saved as the default by its stable id (`grub-set-default osprober-efi-…`).
  A remote reboot into Ubuntu: `sudo grub-reboot 0 && sudo reboot` (Ubuntu for one boot only).
- kdump is turned off: it reserved 512 MB (`crashkernel=`) for crash dumps. A file `/etc/default/grub.d/zz-no-crashkernel.cfg`
  removes `crashkernel=` from the kernel line (files are read in order, `zz-` comes last), `USE_KDUMP=0`,
  `systemctl disable kdump-tools`. The package stays: `ubuntu-server-minimal` depends on it.

## 3. k3s
```bash
curl -sfL https://get.k3s.io | sh -s - --disable traefik
```
| What | Value |
|---|---|
| Version | k3s v1.37.4+k3s1, containerd 2.3.8 |
| Nodes | one: control plane and workloads, `Ready` |
| Datastore | SQLite (k3s default for one server; etcd is for 3+ servers) |
| System pods (`kube-system`) | coredns, local-path-provisioner, metrics-server; ServiceLB pods per LoadBalancer Service |
| Service | systemd unit `k3s`, starts at boot |

**Why k3s:** one binary with the API server, scheduler, controller manager, kubelet and containerd, fits 8 GB.
**Why without Traefik:** our Ingress Controller is F5 NGINX; two controllers would fight for ports 80/443 and for
Ingress objects. It is disabled at install: disabling later makes k3s remove what Traefik deployed.

k3s also runs its own helm-controller: the release `gateway-api-crd` in `kube-system` (CRDs of Gateway API) is from
k3s, not from us.

### 3.1 kubectl from the workstation
- The admin kubeconfig `/etc/rancher/k3s/k3s.yaml` is copied to the workstation; `https://127.0.0.1:6443` becomes
  `https://<server-ip>:6443`; the names `default` (cluster, user, context) become `home-server`.
- Merged into `~/.kube/config` next to other clusters; `kubectl config use-context home-server` selects it.
- The file is full admin access (`system:masters`): readable by the workstation user only, never in Git.

## 4. Request path
```
browser ──HTTP──► <server-ip>:80
   ► ServiceLB pod svclb-nginx-ingress-controller-…   (kube-system; hostPort 80/443 on the node)          L4
   ► Service nginx-ingress-controller                   (type LoadBalancer, EXTERNAL-IP = <server-ip>)
   ► Ingress Controller pod (nginx)                     reads the Ingress rules, proxies to the pods     L7
   ► pod web (one of 3)                                  nginx serves index.html from its image
```
| Link | Installed by | Sees | Chooses |
|---|---|---|---|
| ServiceLB (klipper-lb) | k3s itself | IP and port only (L4) | forwards node port 80/443 to the controller Service |
| Ingress Controller | us, Helm | the whole HTTP request (L7): path, host, headers | matches the Ingress rule, balances between the pod IPs of Service `web` (its endpoints) |
| Service `web` | us, manifest | IP and port (L4), kube-proxy rules on the node | used by everything inside the cluster that calls `web` |

## 5. Site `web` (namespace `lab`)
Built with Kustomize; delivered by Argo CD from `main` (6a). `make web-deploy` (= `kubectl apply -k manifests/web` + wait + look) is only a manual bypass.

| Part | Decision | Why |
|---|---|---|
| Deployment | 3 replicas of our image `ghcr.io/dezxxx/web` (`nginx:1.30.8-alpine` + page + config, built by CI: 6b) | a pod can go without the site going down; rolling update replaces them one by one |
| Labels | `app.kubernetes.io/name: web` | the recommended Kubernetes key; selector, Service and Ingress use it |
| readinessProbe | `GET /healthz` every 5 s | a pod gets traffic only when nginx answers |
| livenessProbe | `GET /healthz` every 10 s, 3 failures | a hung nginx is restarted; it checks nginx only, never neighbours (their failure would restart every pod) |
| `/healthz` | `return 200` in `default.conf`, no access log | does not read files, does not fill the log with probes |
| resources | requests `10m` / `16Mi`, limit memory `64Mi`, no CPU limit | measured ~1m / 5Mi per pod (`kubectl top pods`); over a CPU limit a process is throttled, so none is set. QoS class Burstable |
| ServiceAccount token | `automountServiceAccountToken: false` | nginx never calls the Kubernetes API; a broken-in container finds no token. Pods that need the API get their own ServiceAccount and RBAC |
| Page and config | inside the image (`images/web`); the tag in `images:` of the kustomization | one artifact per version: a changed page builds a new image, a new tag in Git, a new ReplicaSet and a revision. Argo CD pruned the ConfigMaps it tracked, so a `rollout undo` to a revision from before the image fails: roll back with `git revert`. ConfigMaps made by `kubectl apply` before Argo CD were not its own and stayed (9) |
| change-cause | annotation `kubernetes.io/change-cause` on the Deployment | `kubectl rollout history` says what each revision is; it sits outside the pod template, so it alone makes no new ReplicaSet |
| Service | `ClusterIP`, port `http` 80 → container port `http` | stable address in front of pods whose IPs change |
| Ingress | class `nginx`, no host, `/` Prefix → Service `web` port `http`, `ingress.kubernetes.io/ssl-redirect: "false"` | see 6 and 9 (known traps) |

Revisions and roll-back: `make web-history`, `make web-undo` (previous revision), `make web-undo-to REV=N`.
Undo takes the template of an older ReplicaSet (`revisionHistoryLimit` 10); the files stay newer, so the next
`web-deploy` brings the change back: after an undo the file is fixed in Git. Git is the source of truth.

## 6. Ingress Controller: F5 NGINX
| What | Value |
|---|---|
| Chart | `oci://ghcr.io/nginx/charts/nginx-ingress` version 2.9.2 (controller 5.8.2), pulled into `charts/nginx-ingress/` with `helm pull … --untar` |
| Release | `nginx-ingress` in namespace `nginx-ingress` |
| Helm | v4.3.3 on the workstation; Helm is a client: it renders the chart with our values, sends it and exits |
| Our values | `allowEmptyIngressHost: true`, requests `100m` / `128Mi`, limit memory `256Mi` |
| Chart defaults kept | Deployment, 1 replica, Service `LoadBalancer`, IngressClass `nginx`, not the default class |

**Why F5 NGINX:** the community `ingress-nginx` was retired in March 2026; Traefik is off (3).
**Why the chart is in the repository:** what is installed is exactly what was read; `helm template` shows the result
offline. An upgrade is a new `helm pull` of the next version and a diff of the folder.
**Why `allowEmptyIngressHost: true`:** the site is reached by IP; with the chart default (false) an Ingress without
host is ignored. Back to false when sites get names.
**Why `ssl-redirect: "false"` on the Ingress:** an Ingress without host goes into the controller's default server,
which has TLS and redirects HTTP to HTTPS with 301 (moved permanently); there is no certificate yet, so the redirect
led nowhere. Removed together with TLS.
The controller pod calls the API (reads Ingress, Service, EndpointSlice), so it keeps its token with its own
ServiceAccount and RBAC from the chart.

`make ingress-deploy` (= `helm upgrade --install … -f values` + wait + look), `make ingress-history`,
`make ingress-rollback REV=N`. Helm keeps its release history as Secrets in the namespace; a Helm revision is not a
Deployment revision.

## 6a. Argo CD
| What | Value |
|---|---|
| Chart | `argo-cd` 10.20.14 (Argo CD v3.6.7) from `https://argoproj.github.io/argo-helm` (repository `argoproj/argo-helm`); `helm pull … --untar` into `charts/argo-cd/`, SHA-256 of the archive checked against the GitHub release |
| Release | `argocd` in namespace `argocd` |
| Images | `quay.io/argoproj/argocd`, pulled by k3s at install |
| Subchart | `redis-ha` (Redis in 3 copies on 3 nodes) ships with the chart and is off by default: one node, one plain Redis |

**What runs** (`helm template` with our values):
| Object | Does |
|---|---|
| StatefulSet `argocd-application-controller` | compares Git with the cluster and applies the difference |
| Deployment `argocd-repo-server` | clones the repository and renders manifests (YAML, Kustomize, Helm) |
| Deployment `argocd-server` | web UI and API; reached by `port-forward`, not exposed |
| Deployment `argocd-redis` | cache of rendered manifests and state |
| Deployment `argocd-applicationset-controller` | one template → many Applications; the chart has no switch for it |
| Job `argocd-redis-secret-init` | Helm hook before install / upgrade: creates the Redis password Secret, stays `Completed` |
| 3 CRDs | new object kinds, among them `Application` (source in Git → target in the cluster) |

**Our values** (`manifests/argocd/argocd-values.yaml`):
- `dex.enabled: false`: Dex is the SSO (Single Sign-On) bridge to GitHub / Google / LDAP accounts; one user, the built-in
  `admin` (password in Secret `argocd-initial-admin-secret`) is enough.
- `notifications.enabled: false`: Slack / Telegram need a bot token; turned on once secrets are kept out of Git properly.
- Resources: the chart sets none (QoS BestEffort, first to be evicted). Requests and memory limits per component, no CPU
  limits; the numbers are a start, corrected by `kubectl top pods -n argocd`.

| Component | Requests | Memory limit |
|---|---|---|
| controller | 100m / 256Mi | 512Mi |
| repoServer | 50m / 128Mi | 256Mi |
| server | 50m / 64Mi | 128Mi |
| redis | 50m / 32Mi | 64Mi |
| applicationSet | 20m / 32Mi | 64Mi |

**Why Helm and not the plain `install.yaml`:** the same way as the controller: a vendored chart, a short values file,
`upgrade --install`, history and rollback.

`make argocd-deploy` (= `helm upgrade --install … -f values` + wait for the Deployments and the controller StatefulSet + pods),
`make argocd-status`, `make argocd-history`, `make argocd-rollback REV=N`.

**Access.** `argocd-server` is `ClusterIP` only. `make argocd-ui` = `kubectl port-forward svc/argocd-server -n argocd 8080:443`: a
tunnel from the workstation through the API server to https://localhost:8080 while the terminal stays open; the
certificate is self-signed by Argo CD. Login `admin`, password from `make argocd-password` (Secret
`argocd-initial-admin-secret`, base64 decoded by a go-template); delete that Secret once the password is changed.
The UI talks HTTPS, the `argocd` CLI talks gRPC (HTTP/2) on the same port. Exposing it through the Ingress Controller
needs a host and TLS: one Ingress with `--grpc-web` on the CLI, or a second gRPC Ingress (`server.ingressGrpc`), or SSL
passthrough; part of the TLS step.

**Application `web`** (`manifests/argocd/web-application.yaml`, applied once by `make argocd-app-apply`): source = this
repository, `main`, `deploy/k3s-server/manifests/web` (Argo CD finds the `kustomization.yaml` itself); destination = this
cluster (`https://kubernetes.default.svc`), namespace `lab`. Automated sync with `prune` (a file removed from Git removes
its object) and `selfHeal` (a change by hand in the cluster is reverted); both are `false` unless set. The repository is
public: Argo CD reads it without credentials, nothing is configured on GitHub. Argo CD polls Git about every 3 minutes.
Objects already created by `make web-deploy` are adopted when they equal Git: no new ReplicaSet.
With the Application active, a change goes through Git: commit → PR → merge to `main`. `make web-deploy` stays only as a
manual bypass, and `selfHeal` reverts whatever is not in `main`. A rollback is `git revert`, not `rollout undo`.

**How it behaves** (checked on this cluster):
| Event | What Argo CD does | How fast |
|---|---|---|
| first `make argocd-app-apply` over objects made by `make web-deploy` | adopts them: equal to Git → `Synced`, no new ReplicaSet | about a minute |
| a merge to `main` that changes `manifests/web` (page v4, then from a ConfigMap) | `OutOfSync` → sync → new ConfigMap hash, new ReplicaSet | up to ~3 minutes (Git is polled; **Refresh** in the UI checks at once) |
| a change by hand (`kubectl scale deploy/web -n lab --replicas=1`) | `selfHeal`: a partial sync of the same commit back to Git, `replicas: 3`; same ReplicaSet | about 2 seconds (the cluster is watched, not polled) |

What is kept: **History and Rollback** (`status.history`) lists deployments of a new revision only (10 by default); a
self-heal of the same commit is not one. The last operation is in `status.operationState`; every step (`OutOfSync`,
"Initiated automated sync", "Partial sync … succeeded") is an Event in `argocd`, kept about an hour. Longer memory of
such moments is monitoring (notifications, Argo CD metrics).

## 6b. CI: the site image (GitHub Actions → GHCR)
Workflow `.github/workflows/web-image.yml` (repository root), job `build` on a GitHub-hosted `ubuntu-latest` runner:
| Step | Does |
|---|---|
| trigger | a push to `main` that changes `deploy/k3s-server/images/web/**`, or by hand (`workflow_dispatch`, Actions tab) |
| tag | the short commit SHA (`${GITHUB_SHA::7}`): the tag names the commit the image is built from |
| `docker/setup-buildx-action@v4`, `docker/login-action@v4`, `docker/build-push-action@v7` | build `images/web` and push `ghcr.io/dezxxx/web:<sha>`; login with the built-in `GITHUB_TOKEN` |
| write the tag | `sed` sets `newTag` under `images:` in `manifests/web/kustomization.yaml`, commit `chore: web image <sha>` by `github-actions[bot]`, push to `main` |
| delivery | Argo CD sees the commit and deploys it, as any other change of `manifests/web` |

- Permissions in the workflow: `packages: write` (push to GHCR), `contents: write` (the tag commit). Nothing is configured on
  GitHub: a package created by a workflow with `GITHUB_TOKEN` inherits the visibility of the repository, public here, so
  k3s pulls it without credentials.
- A push made with `GITHUB_TOKEN` starts no new workflow run: the tag commit does not build again.
- `concurrency: web-image`: two runs never commit a tag at the same time; the second waits, `git pull --rebase` before the push.
- The image is built from the folder, the tag from the commit: the same files give a new tag on every build. A tag is never
  reused, `latest` is not used (Git would not change, Argo CD would see no difference).
- **Rejected:** Argo CD Image Updater (watches the registry and changes the tag from inside the cluster): one more
  component and writes to Git from the cluster; a commit from the workflow is simpler and stays in the history.

## 6c. Secrets: Sealed Secrets
A `Secret` in Git is only base64: anyone reading the repository reads the password. Argo CD takes everything from Git,
so secrets go to Git **encrypted**. Sealed Secrets is asymmetric encryption: the controller in the cluster holds the
private key; `kubeseal` on the workstation encrypts with the public key; the result, a `SealedSecret`, is safe in Git.

| What | Value |
|---|---|
| Chart | `sealed-secrets` 2.22.0 (controller v0.41.2) from `https://bitnami.github.io/sealed-secrets` (repository `bitnami/sealed-secrets`, formerly `bitnami-labs`); `helm pull … --untar` into `charts/sealed-secrets/`, SHA-256 checked against the GitHub release |
| Release | `sealed-secrets` in `kube-system`: where `kubeseal` looks by default |
| Our values | `fullnameOverride: sealed-secrets-controller` (the name `kubeseal` expects; the chart would say `sealed-secrets`), requests `20m` / `32Mi`, memory limit `128Mi` |
| CLI | `kubeseal` 0.41.2 on the workstation, `kubeseal-0.41.2-windows-amd64.tar.gz` from the same release, SHA-256 checked, installed off drive C and on the user PATH |
| Objects | Deployment `sealed-secrets-controller`, 2 Services (API for `kubeseal`, metrics), ServiceAccount, RBAC; CRD `SealedSecret` from the chart folder `crds/` (installed by Helm, not shown by `helm template`) |

**Flow:** a plain Secret written on the workstation (never committed) → `kubeseal` → `SealedSecret` → Git → Argo CD applies
it → the controller decrypts it → a plain `Secret` in the target namespace → the pod reads it. Argo CD never sees the
password. A `SealedSecret` is bound to its name and namespace: copied elsewhere it does not decrypt.

**The key.** The controller creates a key pair on first start (Secret with label
`sealedsecrets.bitnami.com/sealed-secrets-key` in `kube-system`) and a new one every 30 days; old keys stay, so old
`SealedSecret`s still decrypt, new ones use the newest key. Losing the keys (the cluster) means no `SealedSecret` in Git
can be decrypted. Backup, kept outside the server and out of Git, renewed after each key renewal:
`kubectl get secret -n kube-system -l sealedsecrets.bitnami.com/sealed-secrets-key -o yaml > main.key`; restore:
`kubectl apply -f main.key`, then delete the controller pod.

**Rejected:** SOPS (encryption around the repo, a plugin in Argo CD to decrypt: more moving parts); External Secrets
(needs an external store such as Vault or a cloud secret manager, none here).

**Public certificate in Git:** `manifests/sealed-secrets/sealed-secrets-cert.pem` (`make sealed-secrets-cert` =
`kubeseal --fetch-cert`), so sealing needs no access to the cluster: `kubeseal --cert <file>`, also from CI. Public, safe
in Git; refreshed after each key renewal (an older certificate still works: its key stays in the cluster).
**Backup target:** `make sealed-secrets-backup` writes `sealed-secrets-keys.yaml` into `SEALED_BACKUP_DIR` from `local.mk`
(an existing folder off the server and out of Git); one file, overwritten, because the cluster keeps the old keys.

`make sealed-secrets-deploy` (= `helm upgrade --install … -n kube-system -f values` + `rollout status` + pod),
`make sealed-secrets-status` (release, pod, key Secrets by name only).
`helm list` without `-n` shows only the namespace `default`: the release is seen with `helm list -n kube-system` or `-A`.

## 7. Operations: Makefile
All commands that were run by hand are targets of the `Makefile`; it is the working environment, `make help` lists it.
- Machine data is in `local.mk` (from `local.mk.example`, not in Git).
- `*-deploy` targets are short pipelines: apply → `rollout status` → ReplicaSets / pods.
- `deploy-all` = `ingress-deploy`, then `web-deploy`: the whole cluster in order (the site Ingress needs the IngressClass of the controller); also for an empty cluster.
- Server targets go over SSH: `server-health` (load, memory, disk, k3s), `server-pods` (pods as Linux processes:
  `containerd-shim` → `pause` → `nginx`), `htop`, `k3s-logs`, `firewall`, `poweroff`.
- Look-only targets for the site and the controller: `web-logs` (who answered), `ingress-conf`, `ingress-upstream` (the load balancer: pod IPs and method), `ingress-logs`.
- Argo CD: `argocd-template` (render only), `argocd-deploy`, `argocd-status`, `argocd-history`, `argocd-rollback`,
  `argocd-ui` (port-forward, runs until Ctrl+C), `argocd-password`, `argocd-app-apply` (hands the Applications to Argo CD, once).
- Sealed Secrets: `sealed-secrets-template` (render only), `sealed-secrets-deploy`, `sealed-secrets-status`,
  `sealed-secrets-backup` (keys into `SEALED_BACKUP_DIR`), `sealed-secrets-cert` (public certificate into the repository).
- Run from this folder (`cd deploy/k3s-server` once). kubectl uses the current context (`home-server`).

## 8. Operations and diagnostics
| Question | Commands | What to read |
|---|---|---|
| Is the node loaded? | `uptime`, `free -h`, `df -h /` (`make server-health`) | load average against 4 threads; `available` memory, swap in use; disk use of `/` |
| Which process eats CPU / memory? | `htop` (`make htop`): F5 tree, F6 sort, F3 search, F9 signal | `RES` real memory, `CPU%`, state `R` running / `S` sleeping / `D` waiting for disk / `Z` zombie; SIGTERM (15) asks to stop, SIGKILL (9) kills at once |
| Which pod eats CPU / memory? | `kubectl top nodes`, `kubectl top pods -A` (metrics-server) | real use against requests and limits; the base for sizing resources |
| Pods as Linux processes | `ps -ef --forest \| grep -E 'containerd-shim\|pause\|nginx'` (`make server-pods`) | per pod: `containerd-shim` → `pause` (holds the pod network) → `nginx` master and workers |
| Is k3s alive? | `systemctl is-active k3s`, `journalctl -u k3s -n 50 --no-pager` (`make k3s-logs`) | `active`; errors of the API server, kubelet, containerd |
| A pod does not start or is not ready | `kubectl describe pod -n <ns> <pod>`, `kubectl get events -n <ns> --sort-by=.lastTimestamp` | Events: `FailedScheduling` (no room for requests), `Unhealthy` (probe failed), `OOMKilled` / exit code 137 (memory limit), `ImagePullBackOff`; `QoS Class`, Limits / Requests |
| What did the app say? | `kubectl logs -n lab -l app.kubernetes.io/name=web --prefix` (`make web-logs`), `--previous` after a restart | one line per request the pod answered; `--prefix` names the pod: which replica answered. The client in the line is the controller pod; the real client is the last field (`X-Forwarded-For`) |
| Inside a container | `kubectl exec -it -n lab deploy/web -- sh` | debugging only: files, config, the ServiceAccount mount; nothing is changed by hand |
| Did a rollout finish? | `kubectl rollout status`, `kubectl get rs --sort-by=.metadata.creationTimestamp`, `kubectl rollout history` | the new ReplicaSet `3 3 3`, the old ones `0 0 0` kept for undo |
| Does the Ingress work? | `kubectl describe ingress web -n lab`, `curl.exe -s -i http://<server-ip>/` | event `AddedOrUpdated` = the controller took the rule; the list of backend pod IPs; status code and `Location` of the answer |
| Which pods does the load balancer use? | `kubectl exec -n nginx-ingress deploy/nginx-ingress-controller -- grep -rn -A6 upstream /etc/nginx/conf.d` (`make ingress-upstream`); `ls /etc/nginx/conf.d` (`make ingress-conf`); controller log (`make ingress-logs`) | the `upstream` the controller wrote itself: the IPs of the ready pods (rewritten on every change, e.g. new IPs after a reboot), `random two least_conn` (two random pods, the one with fewer active connections), `max_fails=1 fail_timeout=10s` (a failed pod is skipped for 10 s). An Ingress without host lives in `_default-server.conf` |
| Network and access | `ufw status numbered` (`make firewall`), `ssh -o BatchMode=yes <ssh-user>@<server-ip> hostname`, `ping <server-ip>` | open ports and from where; key login without a password prompt; the server is up |
| What did Argo CD do? | `kubectl get applications -n argocd`, `kubectl get events -n argocd --field-selector involvedObject.name=web --sort-by=.lastTimestamp`, the UI (`make argocd-ui`) | `Synced` / `OutOfSync`, `Healthy` / `Progressing` / `Degraded`; Events: which sync started, to which commit, succeeded or failed and why; History: deployments by commit |

After a reboot of the server: `kubectl get nodes` → `Ready`, pods come back by themselves (`RESTARTS` +1, new pod IPs),
`make check` → 200 (OK).

## 9. Known traps
| Trap | What happens | Fix |
|---|---|---|
| make from PowerShell / IDE | recipes run through cmd: `echo "…"` prints the quotes, `>` `<` `\|` `&` are cmd operators, non-ASCII text breaks | `help` lines in plain ASCII without quotes, those signs or parentheses (under Git Bash `(` is sh syntax) |
| make is 32-bit | Windows shows it SysWOW64 instead of System32: no `ssh.exe`, `CreateProcess failed` | `C:/Windows/Sysnative/OpenSSH/ssh.exe`; under Git Bash plain `ssh` (switch on `MSYSTEM`) |
| Git Bash and Linux paths | `/etc/nginx` in an argument of a Windows program becomes `D:/Program Files/Git/etc/nginx` before `kubectl exec` sends it into the pod | `MSYS_NO_PATHCONV=1` (exported by the Makefile) |
| IDE Run window | not a terminal: `htop` cannot draw, `sudo` cannot ask | run such targets in a terminal |
| new tool on PATH | a running program keeps the PATH it started with | new terminal or restart the IDE |
| `curl` in PowerShell 5.1 | it is `Invoke-WebRequest` | `curl.exe` |
| browser after a 301 to HTTPS | the browser caches a permanent redirect and keeps going to `https://` | type `http://`, or a private window |
| `kubectl get rs` order | sorted by name, not by time | `--sort-by=.metadata.creationTimestamp` |
| `apply -f` / `-k` path | from the wrong folder: `path does not exist` and nothing changes | run from this folder (the Makefile does) |
| memory units | `400m` in memory is 0.4 bytes, not 400 MB | `Mi` / `Gi` |
| waiting for a release by pod label | a Job pod of the release (`argocd-redis-secret-init`) stays `Completed` and never becomes Ready: `kubectl wait pods -l … --for=condition=Ready` hangs until its timeout | wait for Deployments (`condition=Available`) and StatefulSets (`rollout status`) |
| `make web-deploy` with the Application active | the change is applied, then `selfHeal` reverts it to Git `main` within minutes | change the files in Git and merge |
| reboot | GRUB boots Windows by default | `grub-reboot 0` before a remote reboot, or pick Ubuntu in the menu |
| `prune` and objects made by hand | Argo CD prunes only what it tracks (annotation `argocd.argoproj.io/tracking-id`); objects left by an earlier `kubectl apply` stay, here 3 old ConfigMaps in `lab` | list them with `kubectl get cm -n lab -o custom-columns=NAME:.metadata.name,TRACKED:.metadata.annotations.argocd\.argoproj\.io/tracking-id`, check nothing mounts them, delete by hand |
| EndpointSlice in the Argo CD UI | not shown: Argo CD excludes `Endpoints` and `EndpointSlice` by default (`resource.exclusions` in `argocd-cm`), they change on every readiness change | `kubectl get endpointslice -n lab`; the UI Network view shows Ingress → Service → pods |

## 10. Next
1. CI/CD: GitHub Actions builds the `web` image
   into GHCR and writes its tag to Git; Argo CD delivers it (pull model: no inbound access to the server).
2. Secrets out of Git (Sealed Secrets or External Secrets); then Argo CD notifications to Telegram / Slack.
3. The platform services in the cluster, with Postgres, Kafka and Redis.
4. TLS with cert-manager and names: then `ssl-redirect` back on, `allowEmptyIngressHost` back to false, and the Argo CD UI
   behind its own host on the Ingress Controller instead of port-forward.
5. Load tests with `kubectl top` and `htop` on the server; backups; a cloud environment with Terraform.

## 11. AI usage
Claude Code (Anthropic) was used as an assistant and a tool:
- explanations of mechanisms (Kubernetes objects, Helm, Ingress, Linux), checks against current documentation;
- drafts of manifests, the values file, the Makefile and this document, read and agreed line by line.

Every command that changed the server or the cluster (install, network, firewall, SSH, `kubectl apply`, `helm install`
/ `upgrade`, `rollout undo`) was typed and run by the author by hand first and checked by its output; the
`Makefile` only collects commands after that. Decisions (what to install, what to turn off, which risk to accept) are
the author's.
