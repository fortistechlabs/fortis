#!/usr/bin/env python3
"""Post a tweet from tweets.txt to X (twitter) from the terminal. Standard library only.

  ./post-x.py 1            # dry run: shows the tweet and its length, sends nothing
  ./post-x.py --send 1     # asks, then posts it

The four keys come from an X developer app with "Read and write" user authentication
(developer.x.com -> your app -> Keys and tokens). They are read without echo, kept only in
this process, and never written down. Set X_API_KEY / X_API_SECRET / X_ACCESS_TOKEN /
X_ACCESS_SECRET in the environment to skip the prompts.
"""
import base64, getpass, hashlib, hmac, json, os, re, secrets, sys, time, urllib.parse, urllib.request, urllib.error

URL = "https://api.x.com/2/tweets"


def pct(s):
    return urllib.parse.quote(str(s), safe="~")


def sign(method, url, params, consumer_secret, token_secret):
    """OAuth 1.0a HMAC-SHA1 signature of `params` (all oauth_* and query params, no JSON body)."""
    norm = "&".join(f"{pct(k)}={pct(v)}" for k, v in sorted(params.items()))
    base = "&".join([method.upper(), pct(url), pct(norm)])
    key = f"{pct(consumer_secret)}&{pct(token_secret)}"
    return base64.b64encode(hmac.new(key.encode(), base.encode(), hashlib.sha1).digest()).decode()


def tweet_length(text):
    """X counts every link as 23 characters."""
    n = len(text)
    for u in re.findall(r"https?://\S+", text):
        n += 23 - len(u)
    return n


def load_tweets(path):
    parts = re.split(r"^--- \d+\n", open(path).read(), flags=re.M)
    return [p.strip() for p in parts if p.strip()]


def post(text, keys):
    oauth = {
        "oauth_consumer_key": keys["key"],
        "oauth_nonce": secrets.token_hex(16),
        "oauth_signature_method": "HMAC-SHA1",
        "oauth_timestamp": str(int(time.time())),
        "oauth_token": keys["token"],
        "oauth_version": "1.0",
    }
    oauth["oauth_signature"] = sign("POST", URL, oauth, keys["secret"], keys["token_secret"])
    header = "OAuth " + ", ".join(f'{pct(k)}="{pct(v)}"' for k, v in sorted(oauth.items()))
    req = urllib.request.Request(
        URL, data=json.dumps({"text": text}).encode(), method="POST",
        headers={"Authorization": header, "Content-Type": "application/json", "User-Agent": "fortis-post-x"},
    )
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(errors="replace")


def main():
    args = sys.argv[1:]
    send = "--send" in args
    nums = [a for a in args if a.isdigit()]
    if len(nums) != 1:
        sys.exit(__doc__)
    tweets = load_tweets(os.path.join(os.path.dirname(os.path.abspath(__file__)), "tweets.txt"))
    text = tweets[int(nums[0]) - 1]
    n = tweet_length(text)
    print(f"--- tweet {nums[0]} ({n}/280 characters)\n{text}\n---")
    if n > 280:
        sys.exit("too long: not sending")
    if not send:
        print("(dry run: nothing sent. Add --send to post.)")
        return
    env = lambda name, prompt: os.environ.get(name) or getpass.getpass(prompt)
    keys = {
        "key": env("X_API_KEY", "API key (hidden): "),
        "secret": env("X_API_SECRET", "API secret (hidden): "),
        "token": env("X_ACCESS_TOKEN", "Access token (hidden): "),
        "token_secret": env("X_ACCESS_SECRET", "Access token secret (hidden): "),
    }
    if input("post this tweet? [y/N] ").strip().lower() != "y":
        sys.exit("stopped")
    status, body = post(text, keys)
    print(status, body)
    sys.exit(0 if status in (200, 201) else 1)


if __name__ == "__main__":
    main()
