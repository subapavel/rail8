"""Tests for the arithmetic and parsing of bench/counts_bench.py: the medians, the paired changes, the gates and what is read
from psql, pgbench and a plan. Run: python3 -m unittest bench.test_counts_bench"""
import unittest

from bench import counts_bench as cb


class MedianTest(unittest.TestCase):

    def test_the_median_of_an_odd_and_an_even_number_of_values(self):
        self.assertEqual(cb.median([3.0, 1.0, 2.0]), 2.0)
        self.assertEqual(cb.median([4.0, 1.0, 3.0, 2.0]), 2.5)


class BoundedCountsTest(unittest.TestCase):

    def test_a_count_under_a_second_passes_and_one_of_a_second_or_more_fails(self):
        self.assertEqual(cb.over_bound({"hour": 0.42, "flow": 0.09, "key": 0.011}, 1.0), [])
        self.assertEqual(cb.over_bound({"hour": 1.0, "flow": 0.09, "key": 0.011}, 1.0), ["hour"])

    def test_a_count_postgres_ended_fails(self):
        self.assertEqual(cb.over_bound({"hour": None, "flow": 0.09}, 1.0), ["hour"])


class PairedTest(unittest.TestCase):

    def test_the_change_of_intake_is_v37_against_main_in_each_round(self):
        rounds = [{"main": 1000.0, "v37": 990.0}, {"main": 1000.0, "v37": 900.0}, {"main": 800.0, "v37": 840.0}]
        self.assertEqual([round(c, 4) for c in cb.changes(rounds, "rate")], [-0.01, -0.1, 0.05])
        self.assertAlmostEqual(cb.median(cb.changes(rounds, "rate")), -0.01)

    def test_the_change_of_cost_is_the_time_a_message_takes(self):
        rounds = [{"main": 1000.0, "v37": 800.0}]
        self.assertAlmostEqual(cb.changes(rounds, "cost")[0], 0.25)

    def test_a_side_s_rate_carries_the_vacuums_its_run_made_due(self):
        self.assertAlmostEqual(cb.charged(200_000, 10_000.0, 0.0), 10_000.0)
        self.assertAlmostEqual(cb.charged(200_000, 10_000.0, 5.0), 8_000.0)

    def test_healthy_intake_fails_more_than_five_percent_below_main_and_needs_ten_rounds(self):
        ten = [{"main": 1000.0, "v37": 960.0}] * 10
        self.assertEqual(cb.intake_verdict(ten), "pass")
        self.assertEqual(cb.intake_verdict([{"main": 1000.0, "v37": 949.0}] * 10), "fail")
        self.assertEqual(cb.intake_verdict(ten[:9]), "not judged")

    def test_the_storm_returns_to_the_owner_proxy_above_ten_percent(self):
        self.assertEqual(cb.storm_verdict([{"main": 1000.0, "v37": 920.0}] * 10), "within")
        self.assertEqual(cb.storm_verdict([{"main": 1000.0, "v37": 900.0}] * 10), "above")
        self.assertEqual(cb.storm_verdict([{"main": 1000.0, "v37": 500.0}] * 9), "not judged")


class ParseTest(unittest.TestCase):

    def test_the_times_psql_prints(self):
        out = "Time: 241.512 ms\n7|null|1|2|3\nTime: 1.234 ms\nTime: 1500.000 ms (00:01.500)\n"
        self.assertEqual(cb.timings(out), [0.241512, 0.001234, 1.5])

    def test_the_messages_a_second_of_pgbench(self):
        out = "number of transactions actually processed: 2000/2000\ntps = 41.234567 (without initial connection time)\n"
        self.assertAlmostEqual(cb.pgbench_tps(out), 41.234567)

    def test_a_plan_s_buffers_heap_fetches_temporary_files_and_workers(self):
        plan = """Aggregate  (cost=1.00..2.00 rows=1 width=8) (actual time=0.1..240.5 rows=1 loops=1)
  Buffers: shared hit=1200 read=34, temp read=10 written=12
  ->  Gather  (actual time=0.1..200.0 rows=3 loops=1)
        Workers Planned: 2
        Workers Launched: 1
        ->  Parallel Index Only Scan using messages_arrivals on messages m
              Heap Fetches: 7
        ->  Index Only Scan using messages_attempts on messages
              Heap Fetches: 5
Planning Time: 0.5 ms
Execution Time: 240.6 ms
"""
        self.assertEqual(cb.plan_summary(plan), {"execution_ms": 240.6, "shared_hit": 1200, "shared_read": 34,
                                                 "temp_read": 10, "temp_written": 12, "heap_fetches": 12,
                                                 "workers_planned": 2, "workers_launched": 1})


if __name__ == "__main__":
    unittest.main()
