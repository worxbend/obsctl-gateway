#!/usr/bin/env bash
# One EC P-256 key, self-signed certificate and PKCS#12 for a relay, agent or client.
#
# The relay certificate's subject alternative name includes the IPv4 address the
# caller passes (SPEC 4.6). Agent and client certificates get a DNS name only,
# as in the T0.3 spike. Curve, digest and lifetime stay on that spike:
# prime256v1, openssl's default digest, -days 3650.
#
# OBSCTL_PKCS12_PASSWORD is the PKCS#12 password. It is never printed. OpenSSL
# stdout is discarded so a private key PEM cannot reach the console. Stderr is
# shown only when openssl fails, and only when it does not contain a key.
#
# Exit 0 on success, 2 on usage, 1 on a rejected argument, and 1 when openssl fails.

set -Eeuo pipefail

umask 077

scratch_dir=""

cleanup() {
  local status=$?
  # Only the directory mktemp just created. Never a caller path, never /.
  if [[ -n "${scratch_dir}" && "${scratch_dir}" != "/" && -d "${scratch_dir}" ]]; then
    rm -rf -- "${scratch_dir}" || printf '%s\n' "could not remove temporary directory ${scratch_dir}" >&2
  fi
  exit "${status}"
}
trap cleanup EXIT

usage() {
  printf 'usage: OBSCTL_PKCS12_PASSWORD=<password> %s <relay|agent|client> <name> <output-directory> [ipv4]\n' \
    "${0##*/}" >&2
  printf '%s\n' "relay requires an IPv4 address. agent and client take none." >&2
  printf '%s\n' "writes <name>.key, <name>.crt and <name>.p12 in the output directory and refuses to overwrite." >&2
}

die() {
  printf '%s\n' "${1}" >&2
  exit 1
}

require_role() {
  case "${1}" in
    relay | agent | client) ;;
    *) die "role must be relay, agent or client" ;;
  esac
}

# CN is obsctl-<name>, and a commonName holds at most 64 characters.
require_name() {
  local name=${1}
  if [[ ! "${name}" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,56}$ ]]; then
    die "name must be one path segment of letters, digits, '.', '_' or '-'"
  fi
}

require_ipv4() {
  local ip=${1}
  local octet='(0|[1-9][0-9]?|1[0-9]{2}|2[0-4][0-9]|25[0-5])'
  local dotted="^${octet}(\\.${octet}){3}$"
  if [[ ! "${ip}" =~ ${dotted} ]]; then
    die "relay IP must be a dotted IPv4 address"
  fi
}

require_output_directory() {
  local directory=${1}
  if [[ ! -d "${directory}" ]]; then
    die "output directory does not exist: ${directory}"
  fi
  if [[ ! -w "${directory}" ]]; then
    die "output directory is not writable: ${directory}"
  fi
}

require_password() {
  if [[ -z "${OBSCTL_PKCS12_PASSWORD+x}" || -z "${OBSCTL_PKCS12_PASSWORD}" ]]; then
    die "OBSCTL_PKCS12_PASSWORD is required"
  fi
  if [[ "${OBSCTL_PKCS12_PASSWORD}" == *$'\n'* ]]; then
    die "OBSCTL_PKCS12_PASSWORD must be a single line"
  fi
}

refuse_existing() {
  local directory=${1}
  local name=${2}
  local suffix
  for suffix in key crt p12; do
    if [[ -e "${directory}/${name}.${suffix}" ]]; then
      die "refusing to overwrite ${directory}/${name}.${suffix}"
    fi
  done
}

# Keep openssl's console quiet. A failing message is printed only when it has no key.
invoke_openssl() {
  if "$@" > /dev/null 2> "${scratch_dir}/openssl.err"; then
    return 0
  fi
  if grep -q -E 'BEGIN (ENCRYPTED |RSA |EC )?PRIVATE KEY' "${scratch_dir}/openssl.err"; then
    printf '%s\n' "openssl failed and its message was discarded because it contained a private key" >&2
  else
    cat "${scratch_dir}/openssl.err" >&2
  fi
  exit 1
}

write_material() {
  local role=${1}
  local name=${2}
  local directory=${3}
  local ip=${4-}
  local san="DNS:obsctl-${name}"

  if [[ "${role}" == "relay" ]]; then
    san="${san},IP:${ip}"
  fi

  scratch_dir=$(mktemp -d) || die "could not create a temporary directory"
  [[ -n "${scratch_dir}" && -d "${scratch_dir}" && "${scratch_dir}" != "/" ]] \
                                                                              || die "could not create a temporary directory"
  # env: keeps the PKCS#12 password off the process list.
  invoke_openssl command openssl req -x509 -newkey ec \
    -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 3650 \
    -subj "/CN=obsctl-${name}" -addext "subjectAltName=${san}" \
    -keyout "${scratch_dir}/${name}.key" -out "${scratch_dir}/${name}.crt"
  invoke_openssl command openssl pkcs12 -export \
    -in "${scratch_dir}/${name}.crt" -inkey "${scratch_dir}/${name}.key" \
    -name "${name}" -passout env:OBSCTL_PKCS12_PASSWORD \
    -out "${scratch_dir}/${name}.p12"
  chmod 0600 -- "${scratch_dir}/${name}.key" "${scratch_dir}/${name}.p12"
  chmod 0644 -- "${scratch_dir}/${name}.crt"
  mv -- "${scratch_dir}/${name}.key" "${directory}/${name}.key"
  mv -- "${scratch_dir}/${name}.crt" "${directory}/${name}.crt"
  mv -- "${scratch_dir}/${name}.p12" "${directory}/${name}.p12"
  printf '%s\n' \
    "${directory}/${name}.key" \
    "${directory}/${name}.crt" \
    "${directory}/${name}.p12"
}

validate_request() {
  local role=${1}
  local name=${2}
  local directory=${3}
  local argc=${4}
  local ip=${5-}

  require_role "${role}"
  require_name "${name}"
  require_output_directory "${directory}"
  if [[ "${role}" == "relay" ]]; then
    [[ "${argc}" -eq 4 ]] || die "relay requires an IPv4 address"
    require_ipv4 "${ip}"
  elif [[ "${argc}" -ne 3 ]]; then
    die "agent and client take no IP address"
  fi
  require_password
  command -v openssl > /dev/null 2>&1 || die "openssl is required"
  refuse_existing "${directory}" "${name}"
}

main() {
  local role name directory ip

  if [[ ${#} -eq 0 || "${1}" == "-h" || "${1}" == "--help" ]]; then
    usage
    if [[ ${#} -eq 0 ]]; then
      exit 2
    fi
    exit 0
  fi
  if [[ ${#} -lt 3 || ${#} -gt 4 ]]; then
    usage
    exit 2
  fi

  role=${1}
  name=${2}
  directory=${3}
  ip=${4-}
  validate_request "${role}" "${name}" "${directory}" "${#}" "${ip}"
  write_material "${role}" "${name}" "${directory}" "${ip}"
}

main "$@"
