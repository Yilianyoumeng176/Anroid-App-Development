#!/usr/bin/env python3
# analyze_metrics.py
# 用法:
#   pip install pandas numpy matplotlib
#   python analyze_metrics.py --dir . --outdir analysis_output
#
# 说明:
# 1. 只合并 metrics_*.csv，不合并 summary.csv。
# 2. droppedFrames 按“累计值”处理，取每组最大值；如果你的实现不是累计值，请改 compute_stats。
# 3. 有效 FPS = N / (最后 timeMs - 第一 timeMs) * 1000，不使用 CSV 里的 fps 滑动估计。
# 4. IPC/调度开销近似 = totalMs - (detectMs + liveMs + recMs)。
# 5. 异常帧规则：组内 totalMs > median + 3 * 1.4826 * MAD；MAD=0 时用 mean + 3*std。

import argparse
import glob
import os
import re
import numpy as np
import pandas as pd
import matplotlib.pyplot as plt

plt.rcParams["font.sans-serif"] = [
    "SimHei", "Microsoft YaHei", "Noto Sans CJK SC",
    "WenQuanYi Zen Hei", "Arial Unicode MS"
]
plt.rcParams["axes.unicode_minus"] = False

GROUP_COLS = ["processMode", "threads", "maxInFlight"]
REQUIRED_COLS = [
    "timeMs", "processMode", "threads", "maxInFlight",
    "detectMs", "liveMs", "recMs", "totalMs"
]


def safe_name(s):
    return re.sub(r"[^\w\-]+", "_", str(s), flags=re.UNICODE)


def order_values(vals):
    def key(v):
        try:
            return (0, int(v))
        except Exception:
            return (1, str(v))
    return sorted(list(vals), key=key)


def compute_stats(g):
    n = len(g)
    duration_ms = g["timeMs"].max() - g["timeMs"].min()
    duration_s = duration_ms / 1000.0 if duration_ms > 0 else np.nan
    fps_eff = n / duration_s if duration_s and duration_s > 0 else np.nan

    ipc = g["totalMs"] - (g["detectMs"] + g["liveMs"] + g["recMs"])

    dropped = g["droppedFrames"].max() if "droppedFrames" in g.columns else np.nan
    timeout = g["timeoutFrames"].max() if "timeoutFrames" in g.columns else np.nan

    if pd.notna(dropped) and dropped >= 0:
        drop_rate = dropped / (n + dropped) if (n + dropped) > 0 else np.nan
    else:
        drop_rate = np.nan

    return pd.Series({
        "N": n,
        "duration_s": duration_s,
        "fps_eff": fps_eff,

        "detect_mean": g["detectMs"].mean(),
        "detect_p50": g["detectMs"].quantile(0.50),
        "detect_p95": g["detectMs"].quantile(0.95),

        "live_mean": g["liveMs"].mean(),
        "live_p50": g["liveMs"].quantile(0.50),
        "live_p95": g["liveMs"].quantile(0.95),

        "rec_mean": g["recMs"].mean(),
        "rec_p50": g["recMs"].quantile(0.50),
        "rec_p95": g["recMs"].quantile(0.95),

        "total_mean": g["totalMs"].mean(),
        "total_p50": g["totalMs"].quantile(0.50),
        "total_p95": g["totalMs"].quantile(0.95),

        "ipc_overhead_mean": ipc.mean(),
        "ipc_overhead_p50": ipc.quantile(0.50),
        "ipc_overhead_p95": ipc.quantile(0.95),

        "dropped_max": dropped,
        "timeout_max": timeout,
        "drop_rate_approx": drop_rate,

        "sem_min": g["semaphoreAvailable"].min() if "semaphoreAvailable" in g.columns else np.nan,
        "inFlight_max": g["inFlightTasks"].max() if "inFlightTasks" in g.columns else np.nan,
    })


def build_summary(df, with_outlier_count=False):
    rows = []
    for key, g in df.groupby(GROUP_COLS, dropna=False):
        row = {"processMode": key[0], "threads": key[1], "maxInFlight": key[2]}
        row.update(compute_stats(g).to_dict())
        if with_outlier_count:
            row["outlier_count"] = int(g["is_outlier"].sum()) if "is_outlier" in g.columns else 0
        rows.append(row)
    return pd.DataFrame(rows)


def mark_outliers(df):
    df = df.copy()
    df["is_outlier"] = False
    for _, g in df.groupby(GROUP_COLS, dropna=False):
        x = g["totalMs"].astype(float)
        med = x.median()
        mad = (x - med).abs().median()
        if mad > 0:
            threshold = med + 3.0 * 1.4826 * mad
        else:
            std = x.std(ddof=0)
            threshold = x.mean() + 3.0 * std if pd.notna(std) and std > 0 else med
        mask = x > threshold
        df.loc[g.index[mask], "is_outlier"] = True
    return df


def plot_thread_schedule(df, outdir):
    """线程调度：每个 (processMode, maxInFlight) 画 threads 对比。"""
    for (pm, mif), g in df.groupby(["processMode", "maxInFlight"], dropna=False):
        agg = g.groupby("threads", dropna=False).agg(
            total_mean=("totalMs", "mean"),
            total_p95=("totalMs", lambda s: s.quantile(0.95)),
            N=("totalMs", "size")
        ).reset_index()
        agg["threads_str"] = agg["threads"].astype(str)
        agg = agg.sort_values("threads", key=lambda s: s.map(lambda v: order_values([v])[0]))

        x = np.arange(len(agg))
        width = 0.35
        fig, ax = plt.subplots(figsize=(7, 4))
        ax.bar(x - width/2, agg["total_mean"], width, label="totalMean")
        ax.bar(x + width/2, agg["total_p95"], width, label="totalP95")
        ax.set_xticks(x)
        ax.set_xticklabels(agg["threads_str"])
        ax.set_xlabel("推理线程数 threads")
        ax.set_ylabel("端到端延迟 (ms)")
        ax.set_title(f"线程调度对比 | {pm} | maxInFlight={mif}")
        ax.legend()
        ax.grid(axis="y", alpha=0.3)
        fig.tight_layout()
        fname = f"thread_schedule_{safe_name(pm)}_mif{mif}.png"
        fig.savefig(os.path.join(outdir, fname), dpi=150)
        plt.close(fig)


def plot_max_inflight(df, outdir):
    """信号量背压：固定 threads 众数，画 maxInFlight 对比。"""
    if df.empty:
        return
    threads_mode = df["threads"].mode().iloc[0]
    sub = df[df["threads"] == threads_mode].copy()

    for pm, g in sub.groupby("processMode", dropna=False):
        agg = g.groupby("maxInFlight", dropna=False).agg(
            queue_mean=("totalMs", lambda s: np.nan),
            total_mean=("totalMs", "mean"),
            total_p95=("totalMs", lambda s: s.quantile(0.95)),
            N=("totalMs", "size")
        ).reset_index()

        # 重新按原始帧计算排队延迟，避免 agg 里复杂 lambda
        rows = []
        for mif, gg in g.groupby("maxInFlight", dropna=False):
            ipc = gg["totalMs"] - (gg["detectMs"] + gg["liveMs"] + gg["recMs"])
            dropped = gg["droppedFrames"].max() if "droppedFrames" in gg.columns else np.nan
            n = len(gg)
            drop_rate = dropped / (n + dropped) if pd.notna(dropped) and (n + dropped) > 0 else np.nan
            rows.append({
                "maxInFlight": mif,
                "queue_mean": ipc.mean(),
                "queue_p95": ipc.quantile(0.95),
                "total_mean": gg["totalMs"].mean(),
                "total_p95": gg["totalMs"].quantile(0.95),
                "drop_rate_approx": drop_rate,
                "N": n
            })
        agg = pd.DataFrame(rows)
        agg["maxInFlight_str"] = agg["maxInFlight"].astype(str)
        agg = agg.sort_values("maxInFlight", key=lambda s: s.map(lambda v: order_values([v])[0]))

        x = np.arange(len(agg))
        fig, ax1 = plt.subplots(figsize=(8, 4))
        ax1.plot(x, agg["queue_mean"], marker="o", label="排队+IPC开销 mean")
        ax1.plot(x, agg["total_p95"], marker="s", label="totalP95")
        ax1.set_xticks(x)
        ax1.set_xticklabels(agg["maxInFlight_str"])
        ax1.set_xlabel("maxInFlight / Semaphore 许可上限")
        ax1.set_ylabel("延迟 (ms)")
        ax1.set_title(f"信号量背压对比 | {pm} | threads={threads_mode}")
        ax1.grid(alpha=0.3)

        ax2 = ax1.twinx()
        ax2.plot(x, agg["drop_rate_approx"], marker="^", color="tab:red", label="丢帧率近似")
        ax2.set_ylabel("丢帧率近似")

        lines1, labels1 = ax1.get_legend_handles_labels()
        lines2, labels2 = ax2.get_legend_handles_labels()
        ax1.legend(lines1 + lines2, labels1 + labels2, loc="best")
        fig.tight_layout()
        fname = f"max_inflight_{safe_name(pm)}_threads{threads_mode}.png"
        fig.savefig(os.path.join(outdir, fname), dpi=150)
        plt.close(fig)


def plot_box_total(df, outdir):
    """按 threads 画 totalMs 箱线图，每个 (processMode, maxInFlight) 一张。"""
    for (pm, mif), g in df.groupby(["processMode", "maxInFlight"], dropna=False):
        threads_vals = order_values(g["threads"].dropna().unique())
        data = [g[g["threads"] == t]["totalMs"].values for t in threads_vals]
        fig, ax = plt.subplots(figsize=(7, 4))
        ax.boxplot(data, labels=[str(t) for t in threads_vals], showfliers=True)
        ax.set_xlabel("推理线程数 threads")
        ax.set_ylabel("totalMs (ms)")
        ax.set_title(f"totalMs 分布 | {pm} | maxInFlight={mif}")
        ax.grid(axis="y", alpha=0.3)
        fig.tight_layout()
        fname = f"box_total_{safe_name(pm)}_mif{mif}.png"
        fig.savefig(os.path.join(outdir, fname), dpi=150)
        plt.close(fig)


def plot_process_mode(df, outdir):
    """单/双进程对比：如果只有双进程，也会生成一张图。"""
    agg = df.groupby("processMode", dropna=False).agg(
        total_mean=("totalMs", "mean"),
        total_p95=("totalMs", lambda s: s.quantile(0.95)),
        N=("totalMs", "size")
    ).reset_index()
    agg["processMode_str"] = agg["processMode"].astype(str)

    x = np.arange(len(agg))
    width = 0.35
    fig, ax = plt.subplots(figsize=(7, 4))
    ax.bar(x - width/2, agg["total_mean"], width, label="totalMean")
    ax.bar(x + width/2, agg["total_p95"], width, label="totalP95")
    ax.set_xticks(x)
    ax.set_xticklabels(agg["processMode_str"], rotation=15)
    ax.set_ylabel("端到端延迟 (ms)")
    ax.set_title("单/双进程模式对比")
    ax.legend()
    ax.grid(axis="y", alpha=0.3)
    fig.tight_layout()
    fig.savefig(os.path.join(outdir, "process_mode_compare.png"), dpi=150)
    plt.close(fig)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dir", default=".", help="metrics_*.csv 所在目录")
    parser.add_argument("--outdir", default="analysis_output", help="输出目录")
    args = parser.parse_args()

    os.makedirs(args.outdir, exist_ok=True)

    files = sorted(glob.glob(os.path.join(args.dir, "metrics_*.csv")))
    if not files:
        raise SystemExit(f"在 {args.dir} 下没有找到 metrics_*.csv")

    dfs = []
    for f in files:
        df = pd.read_csv(f, encoding="utf-8-sig")
        missing = [c for c in REQUIRED_COLS if c not in df.columns]
        if missing:
            raise SystemExit(f"{f} 缺少列: {missing}")
        df["source_file"] = os.path.basename(f)
        dfs.append(df)

    data = pd.concat(dfs, ignore_index=True)

    # 类型整理：尽量把 threads/maxInFlight 转成数字，失败保留原值
    for col in ["threads", "maxInFlight"]:
        try:
            data[col] = pd.to_numeric(data[col])
        except Exception:
            pass

    data = mark_outliers(data)
    data.to_csv(os.path.join(args.outdir, "all_metrics_merged.csv"), index=False, encoding="utf-8-sig")
    data[data["is_outlier"]].to_csv(os.path.join(args.outdir, "outliers.csv"), index=False, encoding="utf-8-sig")

    summary = build_summary(data, with_outlier_count=True)
    summary.to_csv(os.path.join(args.outdir, "summary_recomputed.csv"), index=False, encoding="utf-8-sig")

    data_no_outlier = data[~data["is_outlier"]].copy()
    summary_no = build_summary(data_no_outlier, with_outlier_count=False)
    summary_no.to_csv(os.path.join(args.outdir, "summary_recomputed_no_outlier.csv"), index=False, encoding="utf-8-sig")

    # 画图
    plot_thread_schedule(data, args.outdir)
    plot_max_inflight(data, args.outdir)
    plot_box_total(data, args.outdir)
    plot_process_mode(data, args.outdir)

    print("\n=== 合并后配置组数 ===")
    print(summary[GROUP_COLS + ["N", "total_mean", "total_p50", "total_p95", "fps_eff", "ipc_overhead_mean", "drop_rate_approx", "outlier_count"]].to_string(index=False))
    print(f"\n输出目录: {os.path.abspath(args.outdir)}")
    print("生成文件:")
    for f in sorted(os.listdir(args.outdir)):
        print(" -", f)


if __name__ == "__main__":
    main()