import unittest

from audit_sportsdb_crests import TARGETS, review, badge_url


class ReviewTests(unittest.TestCase):
    def setUp(self):
        self.target = next(t for t in TARGETS if t[0] == "15107")
        self.badge = "https://r2.thesportsdb.com/images/media/team/badge/example.png"
        self.row = {"idTeam": "123", "strTeam": "Tractor", "strSport": "Soccer",
                    "strCountry": "Iran", "strBadge": self.badge, "strCreativeCommons": "Yes"}

    def test_candidate_is_never_approved(self):
        out = review(self.target, {"teams": [self.row]})
        self.assertEqual(out["status"], "badge-candidate")
        self.assertFalse(out["approved"])
        self.assertEqual(out["candidates"][0]["badge"], self.badge)

    def test_country_sport_and_explicit_provider_conflicts(self):
        for row in (dict(self.row, strCountry="Russia"), dict(self.row, strSport="Ice Hockey"),
                    dict(self.row, idESPN="999"), dict(self.row, strTeam="Tractor Academy")):
            self.assertEqual(review(self.target, {"teams": [row]})["status"], "not-found")

    def test_multiple_candidates_are_not_first_result(self):
        self.assertEqual(review(self.target, {"teams": [self.row, dict(self.row, idTeam="456")]})["status"], "ambiguous")

    def test_url_validation(self):
        self.assertEqual(badge_url(self.badge), self.badge)
        for url in (self.badge + "?key=x", self.badge + "#x", "https://evil.example/crest.png",
                    "https://user@r2.thesportsdb.com/images/media/team/a.png"):
            self.assertIsNone(badge_url(url))

    def test_null_teams(self):
        self.assertEqual(review(self.target, {"teams": None})["status"], "not-found")
