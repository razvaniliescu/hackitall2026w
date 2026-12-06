#!/bin/bash
#SBATCH --job-name=ecg-cnn
#SBATCH --partition=dgxa100
#SBATCH --gres=gpu:1
#SBATCH --cpus-per-task=8
#SBATCH --mem=48G
#SBATCH --time=04:00:00
#SBATCH --output=/export/home/acs/stud/r/razvan.iliescu2912/logs/%x-%j.out
#SBATCH --error=/export/home/acs/stud/r/razvan.iliescu2912/logs/%x-%j.err

# ECG recognition CNN on the FEP cluster. Every step runs hpc_ecg.py inside pytorch_24.08.sif.
#
# Once, on the login node (needs internet; compute nodes have none):
#   bash ~/ecg/ecg-model/hpc/hpc_ecg.sh setup              # pip install --user h5py into the container's Python
#   bash ~/ecg/ecg-model/hpc/hpc_ecg.sh check
#   bash ~/ecg/ecg-model/hpc/hpc_ecg.sh download           # CODE-15% from Zenodo, ~30 GB of zips (PARTS=0-17)
#   (long download: run it inside tmux/screen, or nohup ... &; rerunning resumes)
# Then as jobs:
#   sbatch ~/ecg/ecg-model/hpc/hpc_ecg.sh prepare          # unzip + convert + extract beats (~20-40 min, CPU)
#   sbatch ~/ecg/ecg-model/hpc/hpc_ecg.sh train            # one training run (runs/cnn_full)
#   RUN_NAME=wide sbatch ~/ecg/ecg-model/hpc/hpc_ecg.sh train --width 64 --epochs 60
#   sbatch --array=0-3 ~/ecg/ecg-model/hpc/hpc_ecg.sh sweep  # 4 configurations in parallel (see SWEEP below)
#   squeue -u $USER;  tail -f ~/logs/ecg-cnn-<jobid>.out
# Options as variables: PARTS=6-17 (which CODE-15% parts), ECG_ROOT=~/ecg, SIF=~/pytorch_24.08.sif.
# The prepare step needs no GPU; to leave the A100s free:
#   sbatch --partition=ucsx --gres=gpu:0 --cpus-per-task=16 ~/ecg/ecg-model/hpc/hpc_ecg.sh prepare

set -euo pipefail

STEP="${1:-train}"
shift || true
export ECG_ROOT="${ECG_ROOT:-$HOME/ecg}"
SIF="${SIF:-$HOME/pytorch_24.08.sif}"
PARTS="${PARTS:-0-17}"
CODE="$ECG_ROOT/ecg-model/hpc/hpc_ecg.py"

export PYTHONUNBUFFERED=1
export OMP_NUM_THREADS="${SLURM_CPUS_PER_TASK:-8}"
export TORCHINDUCTOR_CACHE_DIR="$HOME/.cache/torchinductor"
mkdir -p "$HOME/logs" "$ECG_ROOT"

# Configurations for "sbatch --array=0-N hpc_ecg.sh sweep": one per array index.
SWEEP=(
    "--epochs 60 --batch 1024"
    "--epochs 60 --batch 1024 --width 64"
    "--epochs 60 --batch 2048 --temp 0.05"
    "--epochs 60 --batch 1024 --k 8"
)

echo "step=$STEP  job=${SLURM_JOB_ID:-none}  host=$(hostname)  start: $(date)"
[ -f "$SIF" ] || { echo "ERROR: no container at $SIF" >&2; exit 1; }
[ -f "$CODE" ] || { echo "ERROR: no code at $CODE (copy HumanKey/ecg-model and backend-stub to $ECG_ROOT)" >&2; exit 1; }

in_container() {   # GPU flag only when a GPU was allocated
    local nv=""
    if [ -n "${SLURM_JOB_GPUS:-}${CUDA_VISIBLE_DEVICES:-}" ] || nvidia-smi -L >/dev/null 2>&1; then nv="--nv"; fi
    apptainer exec $nv --bind "$HOME:$HOME" "$SIF" "$@"
}

case "$STEP" in
    setup)
        in_container python -c "import h5py" 2>/dev/null && echo "h5py already installed" \
            || in_container python -m pip install --user h5py
        ;;
    check)
        in_container python "$CODE" check
        ;;
    download)
        in_container python "$CODE" download --parts "$PARTS"
        ;;
    prepare)
        in_container python "$CODE" prepare --parts "$PARTS" --workers "${SLURM_CPUS_PER_TASK:-8}" "$@"
        ;;
    train)
        nvidia-smi --query-gpu=name,memory.total --format=csv,noheader
        in_container python "$CODE" train --name "${RUN_NAME:-cnn_full}" "$@"
        ;;
    sweep)
        i="${SLURM_ARRAY_TASK_ID:?use: sbatch --array=0-$(( ${#SWEEP[@]} - 1 )) hpc_ecg.sh sweep}"
        [ "$i" -lt "${#SWEEP[@]}" ] || { echo "ERROR: no SWEEP entry $i" >&2; exit 1; }
        echo "config $i: ${SWEEP[$i]}"
        nvidia-smi --query-gpu=name,memory.total --format=csv,noheader
        # shellcheck disable=SC2086
        in_container python "$CODE" train --name "sweep${SLURM_ARRAY_JOB_ID:-}_$i" ${SWEEP[$i]} "$@"
        ;;
    *)
        echo "usage: hpc_ecg.sh setup|check|download|prepare|train|sweep [args for train_cnn.py]" >&2
        exit 1
        ;;
esac
echo "finished: $(date)"
