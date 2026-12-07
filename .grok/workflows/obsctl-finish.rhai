let meta = #{
    name: "obsctl-finish",
    description: "Phase 6 client TLS plus the remaining gateway SPEC 5 test gaps, then land the clean branches",
    when_to_use: "Finish obsctl phase 6 and the gateway findings that do not need an OCI host",
    phases: [
        #{ title: "Implement", detail: "five clients and the gateway gaps" },
        #{ title: "Review", detail: "one fresh reviewer per tree" },
        #{ title: "Fix", detail: "one fix where the review was not clean" },
        #{ title: "Review again", detail: "only the trees that were fixed" },
        #{ title: "Land", detail: "fast-forward clean branches and push" },
    ],
};

let impl_schema = #{
    "type": "object",
    "required": ["repo", "commit", "branch", "summary"],
    "properties": #{
        "repo": #{ "type": "string" },
        "commit": #{ "type": "string" },
        "branch": #{ "type": "string" },
        "summary": #{ "type": "string" },
    },
};

let review_schema = #{
    "type": "object",
    "required": ["verdict", "required"],
    "properties": #{
        "verdict": #{ "type": "string" },
        "required": #{ "type": "array", "items": #{ "type": "string" } },
    },
};

let repos = [
    #{
        id: "obsctl",
        path: "/home/worxbend/Projects/obsctl",
        branch: "phase6-wss",
        kind: "client",
        note: "Crystal. Connection settings are ConnectionConfig in src/obsctl/config/config.cr. Tests are Crystal specs. This repo shares config.yml keys with obsctl-rs. Use exactly the keys named below.",
    },
    #{
        id: "obsctl-rs",
        path: "/home/worxbend/Projects/obsctl-rs",
        branch: "phase6-wss",
        kind: "client",
        note: "Rust. ConnectionConfig is src/config/model.rs. tokio-tungstenite already enables native-tls. This repo shares config.yml keys with obsctl. Use exactly the keys named below.",
    },
    #{
        id: "obs-stats",
        path: "/home/worxbend/Projects/obs-stats",
        branch: "phase6-wss",
        kind: "client",
        note: "Rust. tokio-tungstenite already enables rustls-tls-native-roots. Keep rustls. Do not switch to native-tls. Put the same three keys on its connection config.",
    },
    #{
        id: "scenedeck",
        path: "/home/worxbend/Projects/scenedeck",
        branch: "phase6-wss",
        kind: "client",
        note: "Rust. obws 0.15 is features [events] only. deny.toml bans rustls, tokio-rustls, native-tls, and tokio-native-tls and records a skip-TLS decision. Enable the tls feature obws needs and allow only the crates that feature pulls. Reverse that deny decision in one comment. Store the same three fields on the connection record.",
    },
    #{
        id: "scenedeck-android",
        path: "/home/worxbend/Projects/scenedeck-android",
        branch: "phase6-wss",
        kind: "client",
        note: "Kotlin. OBS protocol stays in :core:obs. Ktor is the WebSocket client. Import the PKCS#12 into the Android keystore. Store relay fingerprints on the connection profile. Do not log the password or the key. Run the unit tests the module already has. A JVM test of the pin and the client certificate is enough. Do not require a device or an emulator.",
    },
    #{
        id: "gateway",
        path: "/home/worxbend/Projects/obsctl-gateway",
        branch: "finish-gaps",
        kind: "gateway",
        note: "Scala Mill repo. origin/main is 3ffc9f4. Do not edit SPEC.md, PLANS.md, GOALS.md, or CLAUDE.md.",
    },
];

fn rules() {
    let p = "Read the files you will change before you edit them. Match the surrounding style.\n";
    p += "Do not print a password, a private key, a PKCS#12 password, or a PEM block. Tests must use a generated fixture, never a real key.\n";
    p += "Do not weaken or delete a failing test. Do not add a dependency you do not need.\n";
    p += "Do not push. Do not open a pull request. Do not force-push. Do not tag a release.\n";
    p += "If the worktree has changes you did not make, leave them. Commit only the paths you changed.\n";
    p += "Commit with git commit -F. If you cannot make the tests pass, do not commit. Set commit to an empty string and say why in summary.\n";
    p += "Return JSON with repo, commit (the sha, or empty), branch, and summary.\n";
    p
}

fn client_contract() {
    let p = "Keep ws://. Add wss:// with a client certificate and pinned relay fingerprints.\n";
    p += "YAML or config keys, all optional so an old file still loads:\n";
    p += "connection.client_certificate_file is a PKCS#12 path.\n";
    p += "connection.client_certificate_password_env is the name of an environment variable, never the password. Empty means the PKCS#12 has no password.\n";
    p += "connection.relay_fingerprints is a list of sha256: plus 64 hex digits.\n";
    p += "tls false dials ws:// and ignores those three fields.\n";
    p += "tls true with no relay_fingerprints keeps today's system trust store.\n";
    p += "tls true with a non-empty relay_fingerprints list accepts the server only when the leaf fingerprint is in the list. A self-signed relay certificate must work. Do not also require a public CA.\n";
    p += "tls true with client_certificate_file presents that PKCS#12.\n";
    p += "The OBS password handshake stays. wss does not replace it.\n";
    p += "Tests, against a local fixture, not a real OBS and not the public network:\n";
    p += "1. tls with the client certificate and the matching pin opens the WebSocket.\n";
    p += "2. a different server leaf is refused, and the OBS password is not sent.\n";
    p += "3. tls false still opens ws://.\n";
    p += "4. a config that omits the three new keys keeps the old behavior.\n";
    p += "Run the tests you added and the package that holds the dial.\n";
    p
}

fn gateway_contract() {
    let p = "Close the optional SPEC 5 gaps in docs/checkpoints/security-review.md. Read F3, F4, F5, F6, and F7 before editing.\n";
    p += "F3: a test shows the certificate deploy/certs/new-cert.sh writes for role relay is self-signed and its subject alternative name contains the given IP.\n";
    p += "F4: five closes with 4009 on the TLS client door return 429, and an agent route on that listener still does not.\n";
    p += "F5: on the TLS client listener, before the upgrade, an outside address gets 403, and a missing address header gets 403 when the allow-list is non-empty.\n";
    p += "F6: a successful session, a failed session, and the control JSON the agent itself produces do not contain the OBS password. Do not add a config key. The configuration format stays frozen.\n";
    p += "F7: the S8 captured-log scans in EndToEndTest and StackRotationTest fail when an authentication string or a frame body appears.\n";
    p += "Also: UniObsConnectorTest 'an OBS that drops the connection is reported to the sink as 1006' waits 15 seconds for that close only. Do not raise RecordingSink.TimeoutMillis for every test.\n";
    p += "Do not add a caller address. Do not merge the two SessionLog copies. Do not rewrite the codec. Do not change deploy/compose.yaml. StackFiles.readable must still widen the mounted edge key to rw-r--r--.\n";
    p += "After the tests pass, update docs/checkpoints/security-review.md so F3 through F7 say met, each with the test name and the assertion file:line. Do not renumber them.\n";
    p += "From the repo, run ./mill __.compile, then OBSCTL_SLOW=1 ./mill __.test, then ./mill mill.scalalib.scalafmt/checkFormatAll. Quote selectors that contain a star in zsh. Commit only if all three exit 0.\n";
    p
}

fn implement_prompt(repo) {
    let p = "Implement one task. Work only in " + repo.path + " on branch " + repo.branch + ".\n";
    p += repo.note + "\n";
    p += rules();
    if repo.kind == "gateway" {
        p += gateway_contract();
    } else {
        p += client_contract();
    }
    p += "Create the branch from the current default branch if it does not exist. Do not reset the default branch.\n";
    p
}

fn review_prompt(repo, summary) {
    let p = "Read-only review. Do not edit, commit, or push. Repo " + repo.path + ", branch " + repo.branch + ".\n";
    p += "Read the diff against the default branch. Do not trust this summary; open the files: " + summary + "\n";
    p += "verdict is exactly clean or exactly changes. required is an array of strings. An empty required array is valid only when verdict is clean.\n";
    p += "changes only when an Accept line is false, a secret can appear in an error or a log, ws:// broke, a new gateway config key was added, or the tests were not added.\n";
    if repo.kind == "gateway" {
        p += "Accept: F3 self-signed relay cert with the IP SAN; F4 TLS 429 and the agent route stays open; F5 TLS 403 for an outside address and a missing address; F6 no OBS password in control JSON and no new config key; F7 S8 scans reject an authentication string and a frame body; the 1006 drop test waits 15 seconds by itself.\n";
    } else {
        p += "Accept: a test opens wss with the client certificate and the matching pin; a different leaf is refused and the password is not sent; tls false still opens ws://; omitting the three new keys keeps the old behavior.\n";
    }
    p += "Optional nits do not make verdict changes.\n";
    p
}

fn fix_prompt(repo, review_json) {
    let p = "The review was changes. Fix only the required items. Stay in " + repo.path + " on branch " + repo.branch + ".\n";
    p += "Required items: " + review_json + "\n";
    p += rules();
    p += "Do not start a new feature. Commit a new sha if you change files. If you cannot fix them, leave commit empty.\n";
    p
}

fn verdict_of(r) {
    let v = "missing";
    if r != () {
        if r.success == true {
            if type_of(r.output) == "map" {
                if r.output.verdict != () {
                    v = r.output.verdict;
                }
            }
        }
    }
    v
}

fn commit_of(r) {
    let c = "";
    if r != () {
        if r.success == true {
            if type_of(r.output) == "map" {
                if r.output.commit != () {
                    c = r.output.commit;
                }
            }
        }
    }
    c
}

phase("Implement");
let impl_jobs = [];
for repo in repos {
    impl_jobs.push(#{
        prompt: implement_prompt(repo),
        label: "implement:" + repo.id,
        capability_mode: "all",
        output_schema: impl_schema,
    });
}
let impls = parallel(impl_jobs);

phase("Review");
let review_jobs = [];
let index = 0;
for repo in repos {
    let summary = "{}";
    if impls[index] != () {
        if impls[index].success == true {
            summary = json_encode(impls[index].output);
        }
    }
    review_jobs.push(#{
        prompt: review_prompt(repo, summary),
        label: "review:" + repo.id,
        capability_mode: "read-only",
        output_schema: review_schema,
    });
    index += 1;
}
let reviews = parallel(review_jobs);

phase("Fix");
let fix_jobs = [];
let fix_at = [];
index = 0;
for repo in repos {
    if verdict_of(reviews[index]) == "changes" {
        if impls[index] != () {
            fix_jobs.push(#{
                prompt: fix_prompt(repo, json_encode(reviews[index].output)),
                label: "fix:" + repo.id,
                capability_mode: "all",
                resume_from: impls[index].agent_id,
                output_schema: impl_schema,
            });
            fix_at.push(index);
        }
    }
    index += 1;
}
let fix_results = [];
if fix_jobs.len() > 0 {
    fix_results = parallel(fix_jobs);
    log("fixing " + fix_jobs.len().to_string() + " trees");
} else {
    log("no fix required");
}

phase("Review again");
let reviews2 = [];
index = 0;
for repo in repos {
    reviews2.push(reviews[index]);
    index += 1;
}
let again_jobs = [];
let again_at = [];
index = 0;
for slot in fix_results {
    if slot != () {
        if slot.success == true {
            let at = fix_at[index];
            let summary = json_encode(slot.output);
            again_jobs.push(#{
                prompt: review_prompt(repos[at], summary),
                label: "review2:" + repos[at].id,
                capability_mode: "read-only",
                output_schema: review_schema,
            });
            again_at.push(at);
        }
    }
    index += 1;
}
if again_jobs.len() > 0 {
    let again = parallel(again_jobs);
    index = 0;
    for slot in again {
        reviews2[again_at[index]] = slot;
        index += 1;
    }
}

phase("Land");
let rows = [];
index = 0;
for repo in repos {
    rows.push(#{
        id: repo.id,
        path: repo.path,
        branch: repo.branch,
        kind: repo.kind,
        verdict: verdict_of(reviews2[index]),
        commit: commit_of(impls[index]),
    });
    index += 1;
}
let land = "Land only the rows whose verdict is exactly clean and whose commit is not empty. Rows: ";
land += json_encode(rows);
land += "\nFor each such client row: cd to path, fetch is not required, merge --ff-only the branch into the default branch, then git push origin HEAD. Never force. Never tag.\n";
land += "For the gateway row, first check out finish-gaps and run ./mill __.compile, OBSCTL_SLOW=1 ./mill __.test, and ./mill mill.scalalib.scalafmt/checkFormatAll. Only if all three exit 0, check out the default branch and merge --ff-only finish-gaps, then git push origin HEAD. If a gate fails, do not merge and do not push.\n";
land += "Do not edit source. Do not tag v0.1.0 or any release. Do not deploy to OCI. Do not touch a real OBS. Do not switch off a plain door on a host you cannot see.\n";
land += "Skip a row that is not clean. Say which rows you pushed, which you skipped, and that CP4, T5.4, T5.6, CP5, and CP6 stay open because there is no OCI instance and no live OBS session.\n";
let landed = agent(land, #{ label: "land", capability_mode: "all" });
if landed != () && landed.success == true {
    complete(landed.output);
} else {
    complete(#{ summary: "land failed", rows: rows });
}
