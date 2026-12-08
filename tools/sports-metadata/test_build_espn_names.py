import unittest
from build_espn_names import clean, render

class MetadataTest(unittest.TestCase):
    def test_exact_id_and_duplicate_rejection(self):
        rows = [
            ["1", "Q1", "Club", "Клуб"],
            ["1", "Q2", "Other", ""],
            ["2", "Q3", "City", "Сити"],
            ["3", "Q3", "City", "Сити"],
            ["4", "Q4", "Team", "Команда"],
            ["4", "Q4", "Team", "Команда"],
            ["5", "Q5", "No Russian", ""],
        ]
        self.assertEqual(clean(rows), [["4", "Q4", "Team", "Команда"]])

    def test_conflicting_labels_and_invalid_ids(self):
        self.assertEqual(clean([
            ["7", "Q7", "A", "А"], ["7", "Q7", "B", "Б"],
            ["matchtv:8", "Q8", "C", "В"], ["9", "Q9", "D", "Г\n"],
        ]), [])

    def test_render_escapes_kotlin_interpolation_and_chunks(self):
        rows = [[str(i), "Q" + str(i), "Club $name", "Клуб"] for i in range(1, 103)]
        text = render(rows, "test")
        self.assertIn('Club \\$name', text)
        self.assertIn("add1()", text)

if __name__ == "__main__":
    unittest.main()
