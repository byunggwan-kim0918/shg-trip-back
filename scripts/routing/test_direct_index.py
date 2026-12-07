import io
import unittest
from datetime import date
from zipfile import ZipFile

from compare.check_gtfs import active, records


class DirectServiceCalendarTest(unittest.TestCase):
    def test_operator_csv_overrides_weekly_calendar(self):
        source = io.BytesIO()
        with ZipFile(source, 'w') as feed:
            feed.writestr('calendar.csv',
                          'service_id,monday,tuesday,wednesday,thursday,friday,saturday,sunday,start_date,end_date\n'
                          'weekday,1,1,1,1,1,0,0,20260101,20261231\n')
            feed.writestr('calendar_dates.csv',
                          'service_id,date,exception_type\nweekday,20261231,2\nholiday,20261231,1\n')
        with ZipFile(source) as feed:
            weekly = {row['service_id']: row for row in records(feed, 'calendar')}
            exceptions = {(row['service_id'], row['date']): row['exception_type']
                          for row in records(feed, 'calendar_dates')}
        self.assertTrue(active('weekday', date(2026, 12, 30), weekly, exceptions))
        self.assertFalse(active('weekday', date(2026, 12, 31), weekly, exceptions))
        self.assertTrue(active('holiday', date(2026, 12, 31), weekly, exceptions))
        self.assertFalse(active('weekday', date(2027, 1, 4), weekly, exceptions))

    def test_rejects_conflicting_calendar_table_names(self):
        source = io.BytesIO()
        with ZipFile(source, 'w') as feed:
            feed.writestr('calendar.txt', 'service_id\nweekday\n')
            feed.writestr('calendar.csv', 'service_id\nholiday\n')
        with ZipFile(source) as feed:
            with self.assertRaisesRegex(ValueError, 'ambiguous GTFS table'):
                list(records(feed, 'calendar'))


if __name__ == '__main__':
    unittest.main()
