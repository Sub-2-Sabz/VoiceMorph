#!/usr/bin/env bash
# Host-side DSP tests (needs g++, python3, numpy). Runs the exact vm_dsp.h that ships in the app.
set -euo pipefail
cd "$(dirname "$0")"
g++ -O2 -std=c++17 -Wall -shared -fPIC -I../../app/src/main/cpp testapi.cpp -o libvm.so
python3 -I test_dsp.py
