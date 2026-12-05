ALTER TABLE news_candidate ADD COLUMN facts text CHECK (char_length(facts) BETWEEN 1 AND 1000);

CREATE TABLE news_draft_usage (
    usage_date date PRIMARY KEY,
    calls integer NOT NULL CHECK (calls > 0)
);
