"""2단계 하네스의 로그·스레드 덤프 파서 확인(표준 라이브러리 unittest). 측정 전에 돌린다:
python3 -m unittest discover -s docs/memory-diet/02-pools/reproduce -p 'test_*.py'
입력은 3단계 원본 로그·jcmd Thread.print 모양을 줄여 옮긴 것이다(값은 지어냄 아님 — 형식만).
"""
import gzip
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import report_heavy  # noqa: E402
import run_heavy  # noqa: E402

DUMP = '''2026-12-03 01:18:16
Full thread dump OpenJDK 64-Bit Server VM:

"main" #1 [7] prio=5 os_prio=0 cpu=1.0ms elapsed=100s tid=0x1 nid=7 waiting on condition
   java.lang.Thread.State: WAITING (parking)
\tat jdk.internal.misc.Unsafe.park(java.base@21/Native Method)

"http-nio-8080-exec-1" #45 [50] daemon prio=5 os_prio=0 cpu=1.0ms elapsed=100s tid=0x2 nid=50 waiting on condition
   java.lang.Thread.State: WAITING (parking)
\tat jdk.internal.misc.Unsafe.park(java.base@21/Native Method)
\tat org.apache.tomcat.util.threads.TaskQueue.take(TaskQueue.java:120)

"http-nio-8080-exec-2" #46 [51] daemon prio=5 os_prio=0 cpu=1.0ms elapsed=100s tid=0x3 nid=51 waiting on condition
   java.lang.Thread.State: TIMED_WAITING (parking)
\tat java.util.concurrent.SynchronousQueue.poll(SynchronousQueue.java:1)
\tat com.zaxxer.hikari.util.ConcurrentBag.borrow(ConcurrentBag.java:1)
\tat com.zaxxer.hikari.pool.HikariPool.getConnection(HikariPool.java:162)

"http-nio-8080-exec-3" #47 [52] daemon prio=5 os_prio=0 cpu=1.0ms elapsed=100s tid=0x4 nid=52 runnable
   java.lang.Thread.State: RUNNABLE
\tat sun.nio.ch.SocketDispatcher.read0(Native Method)
\tat org.postgresql.core.VisibleBufferedInputStream.read(VisibleBufferedInputStream.java:1)

"http-nio-8080-exec-4" #48 [53] daemon prio=5 os_prio=0 cpu=1.0ms elapsed=100s tid=0x5 nid=53 runnable
   java.lang.Thread.State: RUNNABLE
\tat sun.nio.ch.SocketDispatcher.read0(Native Method)
\tat sun.nio.ch.NioSocketImpl.read(NioSocketImpl.java:1)
\tat com.trova.backend.recommendation.GooglePlacesApiClientImpl.searchNearby(GooglePlacesApiClientImpl.java:1)

"http-nio-8080-exec-5" #49 [54] daemon prio=5 os_prio=0 cpu=1.0ms elapsed=100s tid=0x6 nid=54 waiting on condition
   java.lang.Thread.State: TIMED_WAITING (sleeping)
\tat java.lang.Thread.sleep(java.base@21/Native Method)

"http-nio-8080-exec-6" #50 [55] daemon prio=5 os_prio=0 cpu=1.0ms elapsed=100s tid=0x7 nid=55 runnable
   java.lang.Thread.State: RUNNABLE
\tat com.trova.backend.controller.TripController.getTrip(TripController.java:1)
'''

LOG = '''app-1  | 2026-12-03T01:18:16.107+09:00  WARN 1 --- [io-8080-exec-51] org.hibernate.orm.jdbc.error             : HikariPool-1 - Connection is not available, request timed out after 30295ms (total=10, active=9, idle=1, waiting=82)
app-1  | java.sql.SQLTransientConnectionException: HikariPool-1 - Connection is not available, request timed out after 30497ms (total=10, active=10, idle=0, waiting=45)
app-1  | 2026-12-03T01:18:20.000+09:00 DEBUG 1 --- [l-1:housekeeper] com.zaxxer.hikari.pool.HikariPool        : HikariPool-1 - Before cleanup stats (total=10, active=10, idle=0, waiting=12)
app-1  | 2026-12-03T01:19:00.000+09:00 DEBUG 1 --- [l-1:housekeeper] com.zaxxer.hikari.pool.HikariPool        : HikariPool-1 - Pool stats (total=10/10, idle=0/10, active=10, waiting=90)
app-1  | 2026-12-03T01:30:00.000+09:00 DEBUG 1 --- [l-1:housekeeper] com.zaxxer.hikari.pool.HikariPool        : HikariPool-1 - After cleanup  stats (total=10, active=0, idle=10, waiting=0)
'''


class ThreadDumpTest(unittest.TestCase):

    def test_요청_스레드를_상태별로_센다(self):
        s = run_heavy.summarize_threads(DUMP)
        self.assertEqual(s["all"], 7)
        self.assertEqual(s["exec"], 6)
        self.assertEqual((s["idle"], s["db_wait"], s["db_query"], s["external_io"], s["sleep"], s["running"]), (1, 1, 1, 1, 1, 1))
        self.assertEqual(run_heavy.THREAD_KINDS, report_heavy.THREAD_KINDS)


class HikariLogTest(unittest.TestCase):

    def test_시각이_있는_Hikari_줄만_단계_시간으로_센다(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            with gzip.open(d / "app-log-masked.txt.gz", "wt") as f:
                f.write(LOG)
            ev = report_heavy.hikari_events(d)
            self.assertEqual(len(ev), 4)  # 스택 트레이스 줄(시각 없음)은 빠진다
            t0 = report_heavy.stamp("2026-12-03T01:18:00.000+09:00")
            t1 = report_heavy.stamp("2026-12-03T01:20:00.000+09:00")
            w = report_heavy.hikari_window(ev, t0, t1)
            # Hikari 7 풀 상태 줄(total=10/10 모양)의 waiting=90도 읽는다
            self.assertEqual(w, {"timeout_lines": 1, "waiting_max": 90, "stats_lines": 2})


class ConfigTest(unittest.TestCase):

    def test_후A는_스레드만_200이고_나머지_JVM_설정은_후B와_같다(self):
        configs = Path(__file__).resolve().parent / "configs"
        a = (configs / "c5-c1only-t200.env").read_text().split()
        b = (configs / "c5-c1only.env").read_text().split()
        self.assertIn("SERVER_TOMCAT_THREADS_MAX=200", a)
        self.assertEqual([x for x in a if not x.startswith("SERVER_TOMCAT_")], b)
        for name in report_heavy.ORDER:
            cfg = name.split("-", 1)[1]
            self.assertTrue((configs / f"{cfg}.env").exists(), cfg)


if __name__ == "__main__":
    unittest.main()
