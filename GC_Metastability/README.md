# Summary
This directory contains an example program to demonstrate metastable failures due to Garbage Collection (GC). The mechanism is load-spike → high queue length → high GC behavior → slowdown to requests processing → high queue length. Please refer to Section 5.1 in the paper for more details.

The simulator includes an optional **MAPE-K autonomic controller** (admission control + elastic thread pool). Model details: [`docs/MAPE-K_GC_Metastability.md`](docs/MAPE-K_GC_Metastability.md).

## Dependencies
```bash
sudo apt-get install docker.io
python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
```

## Reference system set up
* Instance type: AWS EC2 m5.large
* OS: Ubuntu 20.04

# Example Usage

```bash
sudo docker build -t exp .
# MAPE-K enabled (default 6th arg = 1)
./run.sh 220 -1 1200 0 256m 1
# Baseline without controller
./run.sh 220 -1 1200 0 256m 0

source .venv/bin/activate
./analyze.py job.csv gc.csv
./plot.py
```

Java CLI:

```text
GCMetastability <rps> <trigger_ms> <exp_dur_s> <auto_detect> [mapek_enable]
```

Outputs: `job.csv` (includes `rejected`), `gc.csv` / `gc.log`, `mapek.csv` (controller trace), `measurement_plots.png`.

Kubernetes manifests: [`k8s/`](k8s/).

# Example Results
![plot](./example_result/GC_Metastability_Example.png)
