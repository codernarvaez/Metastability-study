#!/usr/bin/python3
import math
import sys
from enum import Enum

import pandas as pd

TIME_WINDOW = 1000  # ms


class E(Enum):
    arrival = 1
    start = 2
    completion = 3


def analyze_job_table(job_tbl_path: str) -> pd.DataFrame:
    job_df = pd.read_csv(job_tbl_path)

    # Shed requests never enter the service system; exclude from queue/latency stats.
    if "rejected" in job_df.columns:
        job_df = job_df[job_df["rejected"] == 0].copy()

    job_stats = {"timestamp": [], "qlen": [], "latency": []}

    arrival_df = job_df[["arrival_uptime"]].copy()
    arrival_df["event_type"] = E.arrival.value
    arrival_df.rename(columns={"arrival_uptime": "t"}, inplace=True)

    completion_df = job_df[["completion_uptime"]].copy()
    completion_df["event_type"] = E.completion.value
    completion_df.rename(columns={"completion_uptime": "t"}, inplace=True)

    events_df = pd.concat([arrival_df, completion_df])
    events_df.sort_values(by=["t"], inplace=True)
    events_df = events_df[events_df["t"] > 0]

    rps_stats = {"timestamp": [], "rps": []}
    arrival_uptime_df = job_df[["arrival_uptime"]].copy()

    curr_ts = 0
    accu_num_reqs = 0
    for _, row in arrival_uptime_df.iterrows():
        if curr_ts < math.floor(row["arrival_uptime"] / TIME_WINDOW):
            rps_stats["timestamp"].append(curr_ts)
            rps_stats["rps"].append(accu_num_reqs)
            accu_num_reqs = 0
            curr_ts = math.floor(row["arrival_uptime"] / TIME_WINDOW)
        accu_num_reqs += 1

    curr_ts = 0
    curr_qlen = 0
    for _, row in events_df.iterrows():
        curr_ts = math.floor(row["t"] / TIME_WINDOW)
        if curr_ts not in job_stats["timestamp"]:
            job_stats["timestamp"].append(curr_ts)
            job_stats["qlen"].append(curr_qlen)
        if row["event_type"] == E.arrival.value:
            curr_qlen += 1
        elif row["event_type"] == E.completion.value:
            curr_qlen -= 1
        else:
            print(f"Error! Unknown event type: {row['event_type']}")

    job_df_sorted_by_completion = job_df.sort_values(by=["completion_uptime"])
    curr_ts = 0
    completed_job_counts = 0
    accumulated_latency = 0
    for _, row in job_df_sorted_by_completion.iterrows():
        if curr_ts < math.floor(row["completion_uptime"] / TIME_WINDOW):
            job_stats["latency"].append(
                accumulated_latency / completed_job_counts if completed_job_counts > 0 else 0
            )
            accumulated_latency = 0
            completed_job_counts = 0
            curr_ts = math.floor(row["completion_uptime"] / TIME_WINDOW)
            assert curr_ts in job_stats["timestamp"], f"Error! curr_ts: {curr_ts} not in job_stats"
        if row["completion_t"] > 0:
            completed_job_counts += 1
            accumulated_latency += row["completion_t"] - row["arrival_t"]

    min_len = min(len(job_stats["timestamp"]), len(job_stats["qlen"]), len(job_stats["latency"]))
    job_stats["timestamp"] = job_stats["timestamp"][:min_len]
    job_stats["qlen"] = job_stats["qlen"][:min_len]
    job_stats["latency"] = job_stats["latency"][:min_len]

    job_stats_df = pd.DataFrame(job_stats)
    job_stats_df["latency"] = (job_stats_df["latency"] / 1e6).round(3)  # ms
    job_stats_df.rename(columns={"latency": "latency_ms"}, inplace=True)

    rps_stats_df = pd.DataFrame(rps_stats)
    return job_stats_df.merge(rps_stats_df, on="timestamp", how="outer")


def analyze_gcutil_table(gcutil_tbl_path: str) -> pd.DataFrame:
    """Parse jstat -gcutil output, tolerating missing/partial rows."""
    df = pd.read_csv(gcutil_tbl_path, sep=r"\s+")

    # Normalize column names (jstat may prefix with Timestamp)
    if "Timestamp" not in df.columns and df.columns[0] != "Timestamp":
        # Some dumps start with a banner line; retry skipping bad lines
        df = pd.read_csv(gcutil_tbl_path, sep=r"\s+", on_bad_lines="skip")

    required = ["Timestamp", "S0", "S1", "E", "O", "M", "YGC", "YGCT", "FGC", "FGCT", "GCT"]
    for col in required:
        if col not in df.columns:
            raise ValueError(f"jstat table missing column '{col}'. Found: {list(df.columns)}")

    for col in required:
        df[col] = pd.to_numeric(df[col], errors="coerce")

    # Drop rows with unusable timestamps (headers, truncated lines, NaNs)
    df = df.dropna(subset=["Timestamp"])
    df = df.sort_values("Timestamp").reset_index(drop=True)

    # Floor to whole seconds for alignment with job_stats; keep last sample per second.
    # Forward-fill GC counters across gaps before differencing.
    df["timestamp"] = df["Timestamp"].apply(lambda x: int(math.floor(float(x))))
    df = df.groupby("timestamp", as_index=False).last()

    counter_cols = ["YGC", "YGCT", "FGC", "FGCT", "GCT"]
    level_cols = ["S0", "S1", "E", "O", "M"]
    df[counter_cols + level_cols] = df[counter_cols + level_cols].ffill().bfill()

    gc_stats = {
        "timestamp": [],
        "S0": [],
        "S1": [],
        "E": [],
        "O": [],
        "M": [],
        "YGC": [],
        "YGCT": [],
        "FGC": [],
        "FGCT": [],
        "GCT": [],
    }
    last = {c: 0.0 for c in counter_cols}

    for _, row in df.iterrows():
        gc_stats["timestamp"].append(int(row["timestamp"]))
        for c in level_cols:
            gc_stats[c].append(row[c])
        for c in counter_cols:
            cur = float(row[c])
            delta = cur - last[c]
            # Counter reset / corruption → treat as zero delta, resync
            if delta < 0:
                delta = 0.0
            gc_stats[c].append(delta)
            last[c] = cur

    gc_stats_df = pd.DataFrame(gc_stats)
    gc_stats_df["timestamp"] = gc_stats_df["timestamp"].astype("int64")
    gc_stats_df["YGCT"] = (1000 * gc_stats_df["YGCT"]).round(1)
    gc_stats_df["FGCT"] = (1000 * gc_stats_df["FGCT"]).round(1)
    gc_stats_df["GCT"] = (1000 * gc_stats_df["GCT"]).round(1)
    return gc_stats_df


def main():
    if len(sys.argv) != 3:
        print("Please give a job table and a GC table:")
        print("  ./analyze.py job.csv gc.csv")
        sys.exit(0)

    job_tbl_path = sys.argv[1]
    gc_tbl_path = sys.argv[2]

    job_df = analyze_job_table(job_tbl_path)
    gc_df = analyze_gcutil_table(gc_tbl_path)
    measurement_df = pd.merge(job_df, gc_df, on="timestamp", how="right")
    measurement_df.to_csv("measurement.csv", index=False)
    print(f"Wrote measurement.csv ({len(measurement_df)} rows)")


if __name__ == "__main__":
    main()
