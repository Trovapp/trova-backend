"""prod_data.py의 cleanup SQL 문자열 검사(DB 접속 없음).

실행: cd monitoring/limit && python3 -m unittest test_prod_data -v
"""
import re
import unittest

from prod_data import CLEANUP, LT


def deleted_tables(sql):
    return re.findall(r"^delete from (\w+)", sql, flags=re.MULTILINE)


class CleanupSqlTest(unittest.TestCase):

    def setUp(self):
        self.order = deleted_tables(CLEANUP)

    def before(self, child, parent):
        self.assertIn(child, self.order)
        self.assertIn(parent, self.order)
        self.assertLess(self.order.index(child), self.order.index(parent), f"{child}는 {parent}보다 먼저 지워야 한다")

    def test_여행의_자식_표를_모두_여행보다_먼저_지운다(self):
        for child in ("trip_members", "trip_share_links", "trip_activity", "itineraries", "trip_replan_jobs"):
            self.before(child, "trips")

    def test_일정과_초안의_자식을_먼저_지운다(self):
        self.before("trip_places", "itineraries")
        self.before("notifications", "itineraries")
        self.before("draft_replay_keys", "trip_drafts")
        self.before("bookmarks", "bookmark_folders")
        self.before("saved_places", "processing_jobs")

    def test_사용자를_참조하는_표를_모두_사용자보다_먼저_지운다(self):
        for child in ("notifications", "user_preference_signals", "user_preferences", "trip_replan_jobs",
                      "trip_drafts", "deferred_draft_requests", "trip_members", "trips", "bookmarks",
                      "bookmark_folders", "saved_places", "processing_jobs", "user_consents",
                      "share_keys", "push_subscriptions", "expo_push_tokens"):
            self.before(child, "users")
        self.assertEqual(self.order[-1], "users")

    def test_테스트_사용자만_대상으로_한다(self):
        self.assertIn(f"create temp table lt_users on commit drop as select id from users where {LT};", CLEANUP)
        for line in CLEANUP.strip().splitlines():
            if line.startswith("delete from"):
                self.assertRegex(line, r"\bwhere\b.*\blt_(users|trips)\b", line)

    def test_같은_표를_두_번_지우지_않는다(self):
        self.assertEqual(len(self.order), len(set(self.order)))


if __name__ == "__main__":
    unittest.main()
