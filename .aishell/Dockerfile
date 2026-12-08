FROM aishell:foundation

SHELL ["/bin/bash", "-eo", "pipefail", "-c"]

# Emacs 30.1 (nox build) + markdown-mode + package-lint for knot.el development.
# Bookworm only ships emacs 28.2; knot.el declares (emacs "30.1") in its
# Package-Requires header (see ticket kno-01krkhb71r1p), so emacs is built from
# the GNU tarball with --without-x. emacsclient is installed alongside emacs by
# `make install` and remains the capital-E escape hatch in knot.el's show buffer.
ARG EMACS_VERSION=30.1
RUN apt-get update; \
    apt-get install -y --no-install-recommends \
      build-essential \
      pkg-config \
      libgnutls28-dev \
      libncurses-dev \
      libgmp-dev \
      libjansson-dev \
      libxml2-dev \
      texinfo; \
    curl -fsSL "https://ftp.gnu.org/gnu/emacs/emacs-${EMACS_VERSION}.tar.xz" -o /tmp/emacs.tar.xz; \
    mkdir -p /tmp/emacs-src; \
    tar -xJf /tmp/emacs.tar.xz -C /tmp/emacs-src --strip-components=1; \
    cd /tmp/emacs-src; \
    ./configure \
      --without-x \
      --without-sound \
      --without-dbus \
      --without-mailutils \
      --with-modules; \
    make -j"$(nproc)"; \
    make install; \
    cd /; \
    rm -rf /tmp/emacs-src /tmp/emacs.tar.xz; \
    rm -rf /var/lib/apt/lists/*; \
    emacs --version

# markdown-mode (NonGNU ELPA, present in Emacs 30's default package-archives)
# and package-lint (MELPA) are installed into a system-wide elpa dir, with a
# site-start.el that (package-initialize)s at startup so `emacs --batch -L emacs/`
# picks them up without manual init — matching the previous Debian elpa-* behavior.
RUN mkdir -p /usr/local/share/emacs/site-lisp/elpa; \
    emacs --batch \
      --eval "(require 'package)" \
      --eval "(setq package-user-dir \"/usr/local/share/emacs/site-lisp/elpa\")" \
      --eval "(add-to-list 'package-archives '(\"melpa\" . \"https://melpa.org/packages/\") t)" \
      --eval "(package-initialize)" \
      --eval "(package-refresh-contents)" \
      --eval "(package-install 'markdown-mode)" \
      --eval "(package-install 'package-lint)"; \
    printf '%s\n' \
      "(require 'package)" \
      "(setq package-user-dir \"/usr/local/share/emacs/site-lisp/elpa\")" \
      "(package-initialize)" \
      > /usr/local/share/emacs/site-lisp/site-start.el

# resvg renders SVG to PNG; hyperfine and GNU time (/usr/bin/time) benchmark commands.
RUN apt-get update; \
    apt-get install -y --no-install-recommends \
      resvg \
      hyperfine \
      time; \
    rm -rf /var/lib/apt/lists/*; \
    resvg --version; \
    hyperfine --version; \
    /usr/bin/time --version

# GitHub CLI for PR review and merge. Auth comes from GH_TOKEN, passed through
# by config.yaml; the token is a fine-grained PAT scoped to UniSoma/knot.
ARG GH_VERSION=2.101.0
RUN curl -fsSL "https://github.com/cli/cli/releases/download/v${GH_VERSION}/gh_${GH_VERSION}_linux_amd64.tar.gz" -o /tmp/gh.tar.gz; \
    tar -xzf /tmp/gh.tar.gz -C /tmp; \
    install -m 0755 "/tmp/gh_${GH_VERSION}_linux_amd64/bin/gh" /usr/local/bin/gh; \
    rm -rf /tmp/gh.tar.gz "/tmp/gh_${GH_VERSION}_linux_amd64"; \
    gh --version

# >>> clojure (managed) >>>
# JDK 25 from Eclipse Temurin (foundation only ships JRE 17 headless).
COPY --from=eclipse-temurin:25-jdk-jammy /opt/java/openjdk /opt/java/openjdk
ENV JAVA_HOME=/opt/java/openjdk \
    PATH="/opt/java/openjdk/bin:${PATH}"

ARG CLOJURE_VERSION=1.12.6.1673
RUN curl -fsSL "https://github.com/clojure/brew-install/releases/download/${CLOJURE_VERSION}/linux-install.sh" -o /tmp/linux-install.sh; \
    bash /tmp/linux-install.sh; \
    rm /tmp/linux-install.sh; \
    clojure --version

ARG CLOJURE_LSP_VERSION=2026.07.06-14.34.19
RUN curl -fsSL "https://github.com/clojure-lsp/clojure-lsp/releases/download/${CLOJURE_LSP_VERSION}/clojure-lsp-native-static-linux-amd64.zip" -o /tmp/clojure-lsp.zip; \
    unzip /tmp/clojure-lsp.zip -d /usr/local/bin; \
    rm /tmp/clojure-lsp.zip; \
    clojure-lsp --version

ARG CLJ_KONDO_VERSION=2026.08.04
RUN curl -fsSL "https://github.com/clj-kondo/clj-kondo/releases/download/v${CLJ_KONDO_VERSION}/clj-kondo-${CLJ_KONDO_VERSION}-linux-static-amd64.zip" -o /tmp/clj-kondo.zip; \
    unzip /tmp/clj-kondo.zip -d /usr/local/bin; \
    rm /tmp/clj-kondo.zip; \
    clj-kondo --version

# Clojure MCP
ARG CLOJURE_MCP_VERSION=v0.5.1
ARG CLOJURE_MCP_SHA=c9cdd6bf61b2265954f0445f8bea389c50b09bcb
RUN clojure -Ttools install io.github.bhauman/clojure-mcp "{:git/tag \"${CLOJURE_MCP_VERSION}\" :git/sha \"${CLOJURE_MCP_SHA}\"}" :as mcp

ARG CLOJURE_MCP_LIGHT_VERSION=0.2.2
RUN bbin install https://github.com/bhauman/clojure-mcp-light.git --tag "v${CLOJURE_MCP_LIGHT_VERSION}"; \
    bbin install https://github.com/bhauman/clojure-mcp-light.git --tag "v${CLOJURE_MCP_LIGHT_VERSION}" --as clj-nrepl-eval --main-opts '["-m" "clojure-mcp-light.nrepl-eval"]'; \
    bbin install https://github.com/bhauman/clojure-mcp-light.git --tag "v${CLOJURE_MCP_LIGHT_VERSION}" --as clj-paren-repair --main-opts '["-m" "clojure-mcp-light.paren-repair"]'

ARG CLJ_SURGEON_SHA=8325ff425410569ddc7ecd2fd01afaf8f6a8b140
RUN bbin install https://github.com/realgenekim/clj-surgeon.git --git/sha "${CLJ_SURGEON_SHA}"; \
    curl -fsSL "https://raw.githubusercontent.com/realgenekim/clj-surgeon/${CLJ_SURGEON_SHA}/resources/clj-kondo-admission.py" -o /usr/local/bin/clj-kondo-admission; \
    chmod +x /usr/local/bin/clj-kondo-admission; \
    clj-surgeon --version
# :ls, :declares, and :fix-declares run clj-kondo through this gate and refuse without it.
ENV CLJ_SURGEON_CLJ_KONDO_ADMISSION=/usr/local/bin/clj-kondo-admission
# <<< clojure (managed) <<<

# bbin 0.2.5's wrappers share one /tmp config file, so parallel calls fail
# (knot ticket kno-01m9bjah8h57). Rewrite the ones the block above installed
# as plain sh wrappers; config.yaml's pre_start does the same for knot.
# aishell rebuilds when this Dockerfile changes, not when the script does.
COPY .aishell/plain-bbin-wrappers.bb /usr/local/share/bbin/plain-bbin-wrappers.bb
RUN bb /usr/local/share/bbin/plain-bbin-wrappers.bb clj-surgeon clj-nrepl-eval clj-paren-repair clj-paren-repair-claude-hook; \
    clj-surgeon --version
