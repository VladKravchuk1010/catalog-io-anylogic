"""Aggregate independent replications and build figures from runs.csv."""
import csv
import math
import statistics
import sys
from collections import defaultdict
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
from matplotlib import pyplot as plt
from matplotlib.patches import FancyBboxPatch
from matplotlib.ticker import FuncFormatter


results = Path(sys.argv[1])
figures = results / "Графики"
figures.mkdir(exist_ok=True)
by_case = defaultdict(list)
with (results / "runs.csv").open(newline="", encoding="utf-8") as file:
    for row in csv.DictReader(file):
        by_case[row["scenario"], row["mode"]].append(row)

scenarios = ("base", "rate_low", "rate_high", "rows_low", "rows_high", "rtt_low", "rtt_high")
modes = ("CHATTY", "WIDE", "TARGETED")
mode_labels = ("Много обращений", "Излишняя выборка", "Целевая выборка")
colors = ("#285d93", "#ad5921", "#247363")
t_critical = 2.093024


def interval(values):
    return statistics.mean(values), t_critical * statistics.stdev(values) / math.sqrt(len(values))


stats = {}
for scenario in scenarios:
    for mode in modes:
        rows = by_case[scenario, mode]
        assert len(rows) == 20 and len({row["seed"] for row in rows}) == 20
        mean, margin = interval([float(row["mean_ms"]) for row in rows])
        p95 = statistics.mean(float(row["p95_ms"]) for row in rows)
        wait_db = statistics.mean(float(row["mean_wait_db_ms"]) for row in rows)
        wait_link = statistics.mean(float(row["mean_wait_link_ms"]) for row in rows)
        first = rows[0]
        stats[scenario, mode] = (mean, margin, p95, wait_db, wait_link,
                                 int(first["calls_per_page"]), int(first["bytes_per_page"]))

with (results / "summary.csv").open("w", newline="", encoding="utf-8") as file:
    out = csv.writer(file)
    out.writerow(("scenario", "mode", "mean_ms", "ci95_half_ms", "mean_run_p95_ms",
                  "wait_db_ms", "wait_link_ms", "calls_per_page", "bytes_per_page"))
    for keys, values in stats.items():
        out.writerow((*keys, *(f"{value:.8f}" for value in values[:5]), *values[5:]))

with (results / "paired.csv").open("w", newline="", encoding="utf-8") as file:
    out = csv.writer(file)
    out.writerow(("scenario", "wide_minus_chatty_ms", "ci95_low_ms", "ci95_high_ms"))
    for scenario in scenarios:
        chatty = {row["seed"]: float(row["mean_ms"]) for row in by_case[scenario, "CHATTY"]}
        wide = {row["seed"]: float(row["mean_ms"]) for row in by_case[scenario, "WIDE"]}
        assert chatty.keys() == wide.keys()
        mean, margin = interval([wide[seed] - chatty[seed] for seed in wide])
        out.writerow((scenario, f"{mean:.8f}", f"{mean - margin:.8f}", f"{mean + margin:.8f}"))

plt.rcParams.update({"font.family": "DejaVu Sans", "axes.spines.right": False,
                     "axes.spines.top": False, "font.size": 10})
comma = FuncFormatter(lambda value, _: f"{value:g}".replace(".", ","))
fig, axes = plt.subplots(1, 3, figsize=(10, 4))
factors = (
    (("rate_low", "base", "rate_high"), (3, 12, 24), "Поток, страниц/с"),
    (("rows_low", "base", "rows_high"), (100, 500, 1250), "Размер каталога, товаров"),
    (("rtt_low", "base", "rtt_high"), (1, 4, 12), "Задержка обращения, мс"),
)
for ax, (cases, xs, title) in zip(axes, factors):
    for mode, label, color, marker in zip(modes, mode_labels, colors, ("o", "s", "^")):
        ys = [stats[case, mode][0] for case in cases]
        es = [stats[case, mode][1] for case in cases]
        ax.errorbar(xs, ys, yerr=es, color=color, marker=marker, capsize=3, label=label)
    ax.set_xticks(xs)
    ax.set_xlabel(title)
    ax.set_yscale("log")
    ax.set_ylim(1, 1700)
    ax.set_yticks([1, 10, 100, 1000], labels=["1", "10", "100", "1000"])
    ax.grid(axis="y", alpha=0.3)
axes[0].set_ylabel("Среднее время ответа, мс")
handles, labels = axes[0].get_legend_handles_labels()
fig.legend(handles, labels, loc="upper center", ncol=3, frameon=False, bbox_to_anchor=(0.5, 0.99))
fig.tight_layout(rect=(0, 0, 1, 0.88))
fig.savefig(figures / "Чувствительность.png", dpi=210)
plt.close(fig)

fig, ax = plt.subplots(figsize=(8, 3.4))
base = [stats["base", mode] for mode in modes]
positions = range(3)
ax.barh([i + 0.16 for i in positions], [x[0] for x in base], height=0.28,
        color="#285d93", label="Среднее")
ax.barh([i - 0.16 for i in positions], [x[2] for x in base], height=0.28,
        color="#9d5931", label="Среднее p95 по прогонам")
ax.set_yticks(list(positions), labels=mode_labels)
ax.invert_yaxis()
ax.set_xlabel("Время ответа, мс")
ax.xaxis.set_major_formatter(comma)
ax.grid(axis="x", alpha=0.25)
ax.set_axisbelow(True)
ax.legend(loc="lower right", frameon=False)
fig.tight_layout()
fig.savefig(figures / "Базовый сценарий.png", dpi=210)
plt.close(fig)

fig, ax = plt.subplots(figsize=(9.6, 3.2))
ax.set(xlim=(0, 10), ylim=(0, 3.2))
ax.axis("off")


def block(x, y, width, height, label, fill="#ecf1f7"):
    ax.add_patch(FancyBboxPatch((x, y), width, height, boxstyle="round,pad=0.035",
                                facecolor=fill, edgecolor="#375473", linewidth=1.2))
    ax.text(x + width / 2, y + height / 2, label, ha="center", va="center")


def arrow(start, end):
    ax.annotate("", xy=end, xytext=start, arrowprops={"arrowstyle": "->", "color": "#375473",
                                                     "linewidth": 1.4})


block(0.1, 1.25, 1.65, 0.8, "Запрос\nстраницы")
block(2.15, 1.25, 1.65, 0.8, "Очередь FIFO\nи 4 канала БД")
block(4.2, 1.25, 1.65, 0.8, "Фиксированная\nзадержка")
block(6.25, 1.25, 1.65, 0.8, "Очередь FIFO\nи линия связи")
block(8.3, 1.25, 1.55, 0.8, "Страница\nготова", "#e7f2eb")
for left in (1.75, 3.8, 5.85, 7.9):
    arrow((left, 1.65), (left + 0.4, 1.65))
ax.plot([7.08, 7.08, 2.98], [2.05, 2.65, 2.65], color="#375473", linewidth=1.4)
arrow((2.98, 2.65), (2.98, 2.05))
ax.text(5.03, 2.82, "Следующее обращение за ценой, если оно требуется",
        ha="center", va="center")
ax.text(5, 0.65, "В начале и в конце операции фиксируется модельное время",
        ha="center", va="center", color="#3b5167")
fig.tight_layout()
fig.savefig(figures / "Структура модели.png", dpi=210)
plt.close(fig)
