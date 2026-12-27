#!/usr/bin/env python3
"""
Tomato Live Simulator (G2):
- Spawns 100 riders, 10 restaurants, 50 customers via POST /api/eval/actors
- Sends location pings every 5s for 100 moving riders
- Creates 250 orders over ~2 minutes, signs payment webhooks, marks READY
- Polls rider offers, accepts offers, and progresses orders to DELIVERED
- Verifies zero double assignments and zero capacity violations
"""

import argparse
import hashlib
import hmac
import json
import random
import threading
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

WEBHOOK_SECRET = "whsec_aiopen_r2_test"


def http_req(base_url, method, path, body=None, headers=None):
    url = f"{base_url.rstrip('/')}{path}"
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req_headers = {"Content-Type": "application/json"}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        return e.code, json.loads(raw) if raw else {}


def sign_webhook(raw_body: str) -> str:
    ts = int(time.time())
    sig = hmac.new(
        WEBHOOK_SECRET.encode("utf-8"),
        f"{ts}.{raw_body}".encode("utf-8"),
        hashlib.sha256,
    ).hexdigest()
    return f"t={ts},v1={sig}"


def main():
    parser = argparse.ArgumentParser(description="Tomato Live load & dispatch simulator")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--orders", type=int, default=250)
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--duration-sec", type=int, default=90)
    args = parser.parse_args()

    print(f"Seeding {args.riders} riders, 10 restaurants, 50 customers...")
    status, actors = http_req(
        args.base_url,
        "POST",
        "/api/eval/actors",
        {
            "riders": args.riders,
            "restaurants": 10,
            "customers": 50,
            "near": {"lat": 12.9716, "lng": 77.5946},
            "rider_capacity": 2,
        },
    )
    assert status == 200, f"Failed to seed actors: {status} {actors}"

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]

    rider_pos = {
        r["id"]: [
            12.9716 + random.uniform(-0.02, 0.02),
            77.5946 + random.uniform(-0.02, 0.02),
        ]
        for r in riders
    }

    stop_event = threading.Event()
    stats_lock = threading.Lock()
    order_assignments = {}
    order_ready_ts = {}
    assign_latencies = []
    total_pings = 0
    orders_created = 0
    rider_active = {r["id"]: 0 for r in riders}
    capacity_violations = 0
    double_assignments = 0
    sim_start = time.time()

    def rider_loop(rider):
        nonlocal capacity_violations, double_assignments, total_pings
        rid = rider["id"]
        token = rider["token"]
        headers = {"Authorization": f"Bearer {token}"}
        while not stop_event.is_set():
            lat, lng = rider_pos[rid]
            lat += random.uniform(-0.0008, 0.0008)
            lng += random.uniform(-0.0008, 0.0008)
            rider_pos[rid] = [lat, lng]
            http_req(args.base_url, "POST", f"/api/riders/{rid}/location", {"lat": lat, "lng": lng}, headers)
            with stats_lock:
                total_pings += 1

            st, offers_resp = http_req(args.base_url, "GET", f"/api/riders/{rid}/offers", headers=headers)
            if st == 200:
                for off in offers_resp.get("offers", []):
                    acc_st, _ = http_req(
                        args.base_url,
                        "POST",
                        f"/api/riders/{rid}/offers/{off['offer_id']}/accept",
                        headers=headers,
                    )
                    if acc_st == 200:
                        oid = off["order_id"]
                        accepted_at = time.time()
                        with stats_lock:
                            if oid in order_assignments and order_assignments[oid] != rid:
                                double_assignments += 1
                            order_assignments[oid] = rid
                            if oid in order_ready_ts:
                                assign_latencies.append(accepted_at - order_ready_ts[oid])
                            rider_active[rid] += 1
                            if rider_active[rid] > rider["capacity"]:
                                capacity_violations += 1
                        http_req(args.base_url, "POST", f"/api/orders/{oid}/status", {"status": "PICKED_UP"}, headers)
                        http_req(args.base_url, "POST", f"/api/orders/{oid}/status", {"status": "DELIVERED"}, headers)
                        with stats_lock:
                            rider_active[rid] = max(0, rider_active[rid] - 1)
            stop_event.wait(5.0)

    def create_and_ready_order(idx):
        nonlocal orders_created
        cust = random.choice(customers)
        rest = random.choice(restaurants)
        st, order = http_req(
            args.base_url,
            "POST",
            "/api/orders",
            {
                "restaurant_id": rest["id"],
                "items": [{"name": "Masala Dosa", "qty": 1}],
                "total": 250,
                "delivery_lat": 12.9716 + random.uniform(-0.015, 0.015),
                "delivery_lng": 77.5946 + random.uniform(-0.015, 0.015),
            },
            headers={
                "Authorization": f"Bearer {cust['token']}",
                "Idempotency-Key": f"sim-{idx}-{uuid.uuid4()}",
            },
        )
        if st not in (200, 201):
            return
        with stats_lock:
            orders_created += 1
        oid = order["id"]
        evt = json.dumps(
            {"id": f"evt_{uuid.uuid4().hex}", "type": "payment.succeeded", "data": {"order_id": oid, "amount": 250}},
            separators=(",", ":"),
        )
        req = urllib.request.Request(
            f"{args.base_url.rstrip('/')}/api/payments/webhook",
            data=evt.encode("utf-8"),
            headers={"Content-Type": "application/json", "X-Signature": sign_webhook(evt)},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                resp.read()
        except urllib.error.HTTPError:
            return
        r_st, _ = http_req(
            args.base_url,
            "POST",
            f"/api/orders/{oid}/status",
            {"status": "READY"},
            headers={"Authorization": f"Bearer {rest['token']}"},
        )
        if r_st == 200:
            with stats_lock:
                order_ready_ts[oid] = time.time()

    rider_threads = [threading.Thread(target=rider_loop, args=(r,), daemon=True) for r in riders]
    for t in rider_threads:
        t.start()

    time.sleep(2)
    print(f"Creating {args.orders} orders over {args.duration_sec}s...")
    interval = args.duration_sec / max(args.orders, 1)
    with ThreadPoolExecutor(max_workers=16) as pool:
        for i in range(args.orders):
            pool.submit(create_and_ready_order, i)
            time.sleep(interval)

    print("Waiting 15s for remaining dispatches to settle...")
    time.sleep(15)
    stop_event.set()
    for t in rider_threads:
        t.join(timeout=2)

    elapsed = max(time.time() - sim_start, 0.001)
    dispatched_pct = (len(order_assignments) / max(orders_created, 1)) * 100.0
    assign_latencies.sort()
    p50 = assign_latencies[len(assign_latencies) // 2] if assign_latencies else 0.0
    p95 = assign_latencies[int(len(assign_latencies) * 0.95)] if assign_latencies else 0.0

    print(f"Orders created: {orders_created}/{args.orders}")
    print(f"Orders assigned & delivered: {len(order_assignments)} ({dispatched_pct:.1f}%)")
    print(f"Assign latency p50 / p95: {p50:.2f}s / {p95:.2f}s")
    print(f"Location pings/sec: {total_pings / elapsed:.1f} (total {total_pings})")
    print(f"Double assignments: {double_assignments}")
    print(f"Capacity violations: {capacity_violations}")
    assert double_assignments == 0, "Double assignment detected!"
    assert capacity_violations == 0, "Capacity violation detected!"


if __name__ == "__main__":
    main()
