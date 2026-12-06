import unittest
from prompt_timeline import validate_segments, model_schedule
from server import validate_request


def timeline():
    return [{'end': 2., 'prompt': 'Walk forward.'}, {'end': 4., 'prompt': 'Stand still.'}]


class TimelineTests(unittest.TestCase):
    def test_schedule_rounds_cumulative_ends_without_length_drift(self):
        self.assertEqual(model_schedule('walk', 4), (['walk'], [120]))
        data = timeline(); data[0]['end'] = 1.51
        self.assertEqual(model_schedule('', 4, data), (['Walk forward.', 'Stand still.'], [46, 74]))
        # Eight half-second segments map to 15 model samples each.  Using 0.51
        # repeatedly leaves the final endpoint one sample short after rounding.
        data = [{'end': (15 * i - 1) / 30., 'prompt': 'wave'} for i in range(1, 8)] + [{'end': 4., 'prompt': 'stand'}]
        lengths = model_schedule('', 4, data)[1]
        self.assertEqual(sum(lengths), 120)
        self.assertTrue(all(n >= 15 for n in lengths))

    def test_request_copy_and_strip(self):
        source = timeline(); source[0]['prompt'] = ' Walk. '
        result = validate_request(dict(prompt='walk', segments=source))['segments']
        source[0]['prompt'] = 'mutated'
        self.assertEqual(result[0]['prompt'], 'Walk.')
        self.assertIsNone(validate_segments(None, 4))

    def test_reject_invalid_fields_types_order_duration_and_text(self):
        bad = [[], {}, timeline() * 5]
        for field, value in [('end', True), ('end', '2'), ('end', float('nan')), ('end', float('inf')),
                             ('end', 0), ('end', 4.01), ('end', .1), ('prompt', ''), ('prompt', '  '),
                             ('prompt', None), ('prompt', 'x' * 2001)]:
            data = timeline(); data[0][field] = value; bad.append(data)
        data = timeline(); data[1]['end'] = 3; bad.append(data)
        data = timeline(); data[1]['end'] = 2; bad.append(data)
        data = timeline(); data[0]['unknown'] = 1; bad.append(data)
        data = timeline(); del data[0]['prompt']; bad.append(data)
        for data in bad:
            with self.subTest(data=data), self.assertRaises(ValueError): validate_segments(data, 4)

    def test_transition_minimum_and_total_character_budget(self):
        data = [{'end': .5, 'prompt': 'x' * 1000}, {'end': 4, 'prompt': 'y' * 1000}]
        self.assertEqual(model_schedule('', 4, data)[1], [16, 104])
        data[1]['prompt'] += 'z'
        with self.assertRaises(ValueError): validate_segments(data, 4)
        data = timeline(); data[0]['end'] = .44
        with self.assertRaises(ValueError): validate_segments(data, 4)

if __name__ == '__main__': unittest.main()
