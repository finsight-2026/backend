CREATE TABLE news_morning_run (
    edition_date date PRIMARY KEY,
    state text NOT NULL,
    attempts integer NOT NULL DEFAULT 0,
    updated_at timestamptz NOT NULL DEFAULT now()
);
