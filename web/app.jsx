import React, { useState, useEffect } from "react";
import { createRoot } from "react-dom/client";

async function api(path, body) {
  const r = await fetch(
    "/api/" + path,
    body instanceof Blob
      ? { method: "PUT", body }
      : body
        ? {
            method: "POST",
            body: JSON.stringify(body),
            headers: { "Content-Type": "application/json" },
          }
        : {},
  );
  if (!r.ok) throw Error((await r.json()).message || r.statusText);
  return r.json();
}
const size = (b) =>
  b < 1024
    ? b + " B"
    : b < 1048576
      ? (b / 1024).toFixed(1) + " KiB"
      : (b / 1048576).toFixed(1) + " MiB";
const digest = async (blob) =>
  Array.from(
    new Uint8Array(
      await crypto.subtle.digest("SHA-256", await blob.arrayBuffer()),
    ),
    (b) => b.toString(16).padStart(2, "0"),
  ).join("");
function App() {
  const [data, set] = useState(),
    [busy, lock] = useState(false),
    [msg, say] = useState(""),
    [percent, progress] = useState(0),
    [err, warn] = useState(""),
    [filter, search] = useState("");
  const stop = React.useRef(false);
  useEffect(() => {
    const refresh = () =>
      api("cluster")
        .then(set)
        .catch((e) => warn(e.message));
    refresh();
    const t = setInterval(refresh, 1800);
    return () => clearInterval(t);
  }, []);
  async function upload(file) {
    if (!file || busy) return;
    lock(true);
    stop.current = false;
    warn("");
    progress(0);
    const key =
      "upload:" + JSON.stringify([file.name, file.size, file.lastModified]);
    try {
      let session = JSON.parse(localStorage.getItem(key) || "null"),
        done = {};
      if (session) {
        const info = await api("uploads/" + session.id).catch(() => null);
        if (!info || info.version) session = null;
        else for (const p of info.parts) done[p.idx] = p.hash;
      }
      if (!session) {
        session = await api("uploads", { name: file.name, bytes: file.size });
        localStorage.setItem(key, JSON.stringify(session));
      }
      const { id, chunkSize } = session;
      for (let pos = 0, i = 0; pos < file.size; pos += chunkSize, i++) {
        if (stop.current) {
          say("Paused. Select the same file to resume.");
          return;
        }
        const part = file.slice(pos, pos + chunkSize);
        say(
          file.name +
            " · Part " +
            (i + 1) +
            " of " +
            Math.ceil(file.size / chunkSize),
        );
        if (done[i]) {
          if ((await digest(part)) !== done[i]) {
            localStorage.removeItem(key);
            throw Error(
              "Previous bytes differ. Select the file again to start fresh.",
            );
          }
        } else await api("uploads/" + id + "/" + i, part);
        progress(Math.min(100, (100 * (pos + chunkSize)) / file.size));
      }
      const result = await api("uploads/" + id + "/complete", {});
      localStorage.removeItem(key);
      say("Saved version " + result.version);
      set(await api("cluster"));
    } catch (e) {
      warn(e.message + " · Select the file again to resume.");
    } finally {
      lock(false);
    }
  }
  const c = data?.cluster,
    s = data?.sizes;
  return (
    <>
      <header>
        <div>
          <i>▤</i> Harbor{" "}
          <span>Object storage &nbsp; / &nbsp; Local cluster</span>
        </div>
      </header>
      <main>
        <h1>Storage overview</h1>
        {err && <p role="alert">{err}</p>}
        {c && (
          <>
            <div className="grid">
              {[
                ["Logical size", size(s.logical)],
                ["Unique data", size(s.stored)],
                [
                  "Deduplication",
                  s.logical
                    ? ((1 - s.stored / s.logical) * 100).toFixed(1) + "%"
                    : "—",
                ],
                ["Replicas restored", c.repaired],
              ].map(([k, v]) => (
                <article key={k}>
                  <small>{k}</small>
                  <h3>{v}</h3>
                </article>
              ))}
            </div>
            <section className="nodes">
              <div className="row">
                <strong>Replica placement</strong>
                <small>
                  {c.live.length} nodes online · {c.degraded} under-replicated ·
                  Target 2×
                </small>
              </div>
              <div className="grid">
                {Object.entries(c.copies).map(([node, n]) => (
                  <article key={node}>
                    <div className="row">
                      <strong>{node}</strong>
                      <em className={c.live.includes(node) ? "" : "bad"}>
                        {c.live.includes(node) ? "Online" : "Offline"}
                      </em>
                    </div>
                    <h3>
                      {n} <small>chunks</small>
                    </h3>
                    <progress value={n} max={c.blocks || 1} />
                  </article>
                ))}
              </div>
              <small>
                Last integrity scan &nbsp;{" "}
                {c.scrubbed
                  ? new Date(c.scrubbed).toLocaleTimeString()
                  : "Pending"}{" "}
                · {c.blocks} tracked chunks
              </small>
            </section>
            <section>
              <div className="row">
                <strong>Object versions</strong>
                <input
                  placeholder="Filter by file name"
                  aria-label="Filter"
                  value={filter}
                  onChange={(e) => search(e.target.value)}
                />
              </div>
              <div
                className="upload"
                onDragOver={(e) => e.preventDefault()}
                onDrop={(e) => {
                  e.preventDefault();
                  upload(e.dataTransfer.files[0]);
                }}
              >
                <div className="row">
                  <div>
                    <strong>{msg || "Drop a file here"}</strong>
                    <small>
                      Uploads resume in 1 MiB parts. Reuse a name to save a new
                      version.
                    </small>
                  </div>
                  <input
                    hidden
                    id="file"
                    type="file"
                    onChange={(e) => {
                      upload(e.target.files[0]);
                      e.target.value = "";
                    }}
                  />
                  {busy ? (
                    <button onClick={() => (stop.current = true)}>Pause</button>
                  ) : (
                    <button
                      className="primary"
                      onClick={() => document.querySelector("#file").click()}
                    >
                      Upload file ↑
                    </button>
                  )}
                </div>
                {busy && <progress value={percent} max="100" />}
              </div>
              <div className="scroll">
                <table>
                  <thead>
                    <tr>
                      {["File", "Version", "Size", "Published", ""].map((k) => (
                        <th key={k}>{k}</th>
                      ))}
                    </tr>
                  </thead>
                  <tbody>
                    {data.objects
                      .filter((f) => f.name.includes(filter))
                      .map((f) => (
                        <tr key={f.id}>
                          <td>{f.name}</td>
                          <td>v{f.version}</td>
                          <td>{size(f.bytes)}</td>
                          <td>{new Date(f.finished).toLocaleString()}</td>
                          <td>
                            <a href={"/api/objects/" + f.id}>Download ↓</a>
                          </td>
                        </tr>
                      ))}
                  </tbody>
                </table>
              </div>
            </section>
          </>
        )}
      </main>
    </>
  );
}
createRoot(document.getElementById("root")).render(<App />);
