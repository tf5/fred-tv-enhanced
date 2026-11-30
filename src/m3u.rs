use std::io::{Seek, Write};
use std::path::Path;
use std::sync::LazyLock;
use std::{
    collections::HashMap,
    fs::File,
    io::{BufRead, BufReader},
};

use anyhow::{Context, Result, bail};
use regex::{Captures, Regex};
use rusqlite::Connection;
use types::{Channel, Source};

use crate::utils;
use crate::{
    media_type,
    sql::{self, set_channel_group_id},
    types::{self, ChannelHttpHeaders},
    utils::get_user_agent_from_source,
};

static NAME_REGEX: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"tvg-name="(?P<name>[^"]*)""#).unwrap());
static NAME_REGEX_ALT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#",(?P<name>[^\n\r\t]*)"#).unwrap());
static ID_REGEX: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"tvg-id="(?P<id>[^"]*)""#).unwrap());
static LOGO_REGEX: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"tvg-logo="(?P<logo>[^"]*)""#).unwrap());
static GROUP_REGEX: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"group-title="(?P<group>[^"]*)""#).unwrap());

static HTTP_ORIGIN_REGEX: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"http-origin=(?P<origin>.+)"#).unwrap());
static HTTP_REFERRER_REGEX: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"http-referrer=(?P<referrer>.+)"#).unwrap());
static HTTP_USER_AGENT_REGEX: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"http-user-agent=(?P<user_agent>.+)"#).unwrap());

pub fn read_m3u8(source: Source) -> Result<()> {
    let path = source.url.as_deref().context("no file path found")?;
    let file = File::open(path).context("Failed to open m3u8 file")?;
    let mut sql = sql::get_conn()?;
    refresh_playlist(&mut sql, source, BufReader::new(file))
}

fn refresh_playlist(sql: &mut Connection, mut source: Source, reader: impl BufRead) -> Result<()> {
    let tx = sql.transaction()?;
    let modified = sql::start_refresh(&tx, &mut source)?;
    let source_id = source.id.context("no source id")?;
    let mut groups = HashMap::new();
    let mut pending = None;
    let mut headers = ChannelHttpHeaders::default();
    let mut has_headers = false;
    let mut imported = 0;

    for (index, line) in reader.lines().enumerate() {
        let line_number = index + 1;
        let line = line.with_context(|| format!("Failed to read M3U line {line_number}"))?;
        let line = line.trim().trim_start_matches('\u{feff}');
        let tag = line.to_ascii_uppercase();
        if tag.starts_with("#EXTINF:") {
            if pending.is_some() {
                bail!("Missing stream URL before M3U line {line_number}");
            }
            pending = Some(line.to_owned());
            headers = ChannelHttpHeaders::default();
            has_headers = false;
        } else if tag.starts_with("#EXTVLCOPT:") && pending.is_some() {
            has_headers |= set_http_headers(line, &mut headers);
        } else if !line.is_empty() && !line.starts_with('#') {
            let Some(entry) = pending.take() else {
                continue;
            };
            let mut channel = get_channel_from_lines(entry, line.to_owned(), source_id)
                .with_context(|| format!("Invalid M3U channel at line {line_number}"))?;
            set_channel_group_id(&mut groups, &mut channel, &tx, &source_id, modified)?;
            let channel_id = sql::insert_channel(&tx, channel, modified)?;
            sql::set_channel_headers(
                &tx,
                channel_id,
                has_headers.then(|| std::mem::take(&mut headers)),
            )?;
            imported += 1;
        }
    }
    if pending.is_some() {
        bail!("Missing stream URL at the end of the M3U playlist");
    }
    if imported == 0 {
        bail!("No channels found in the M3U playlist");
    }
    sql::delete_stale(&tx, source_id, modified)?;
    sql::analyze(&tx)?;
    tx.commit()?;
    Ok(())
}

pub async fn get_m3u8_from_link(source: Source) -> Result<()> {
    let user_agent = get_user_agent_from_source(&source)?;
    let client = reqwest::Client::builder().user_agent(user_agent).build()?;
    let url = source.url.clone().context("Invalid source")?;
    let mut response = client
        .get(&url)
        .send()
        .await
        .map_err(reqwest::Error::without_url)?;
    if !response.status().is_success() {
        tracing::error!(
            "Failed to get m3u8 from link, status: {}",
            response.status()
        );
        bail!(
            "Failed to get m3u8 from link, status: {}",
            response.status()
        );
    }
    let directory = Path::new(utils::TEMP_PATH.get().context("no temp path")?);
    std::fs::create_dir_all(directory)?;
    let mut file = tempfile::tempfile_in(directory)?;
    while let Some(chunk) = response.chunk().await.map_err(reqwest::Error::without_url)? {
        file.write_all(&chunk)?;
    }
    file.rewind()?;
    let mut sql = sql::get_conn()?;
    refresh_playlist(&mut sql, source, BufReader::new(file))
}

fn extract_non_empty_capture(caps: Captures) -> Option<String> {
    caps.get(1)
        .map(|m| m.as_str().to_string())
        .filter(|s| !s.trim().is_empty())
}

fn set_http_headers(line: &str, headers: &mut ChannelHttpHeaders) -> bool {
    if let Some(origin) = HTTP_ORIGIN_REGEX
        .captures(&line)
        .and_then(extract_non_empty_capture)
    {
        headers.http_origin = Some(origin);
        return true;
    } else if let Some(referrer) = HTTP_REFERRER_REGEX
        .captures(&line)
        .and_then(extract_non_empty_capture)
    {
        headers.referrer = Some(referrer);
        return true;
    } else if let Some(user_agent) = HTTP_USER_AGENT_REGEX
        .captures(&line)
        .and_then(extract_non_empty_capture)
    {
        headers.user_agent = Some(user_agent);
        return true;
    }
    return false;
}

fn get_channel_from_lines(first: String, mut second: String, source_id: i64) -> Result<Channel> {
    second = second.trim().to_string();
    if second.is_empty() {
        bail!("second line is empty");
    }
    let name = NAME_REGEX
        .captures(&first)
        .and_then(extract_non_empty_capture)
        .or_else(|| {
            let id = || {
                ID_REGEX
                    .captures(&first)
                    .and_then(extract_non_empty_capture)
            };
            let name_alt = || {
                NAME_REGEX_ALT
                    .captures(&first)
                    .and_then(extract_non_empty_capture)
            };
            return name_alt().or(id());
        })
        .context("Couldn't find name from Name or ID")?;
    let group = GROUP_REGEX
        .captures(&first)
        .and_then(extract_non_empty_capture);
    let image = LOGO_REGEX
        .captures(&first)
        .and_then(extract_non_empty_capture);
    let channel = Channel {
        id: None,
        name: name.trim().to_string(),
        group: group.map(|x| x.trim().to_string()),
        image: image.map(|x| x.trim().to_string()),
        url: Some(second.clone()),
        media_type: get_media_type(second),
        source_id: Some(source_id),
        series_id: None,
        group_id: None,
        favorite: false,
        stream_id: None,
        tv_archive: None,
        season_id: None,
        episode_num: None,
    };
    Ok(channel)
}

fn get_media_type(url: String) -> u8 {
    let media_type = if url.ends_with(".mp4") || url.ends_with(".mkv") {
        media_type::MOVIE
    } else {
        media_type::LIVESTREAM
    };
    return media_type;
}

#[cfg(test)]
mod test_m3u {
    use super::{get_channel_from_lines, refresh_playlist};
    use crate::{source_type, sql::tests::in_memory_catalog, types::Source};

    #[test]
    fn invalid_refresh_preserves_the_existing_catalog() {
        let mut db = in_memory_catalog();
        let source = Source {
            id: None,
            name: "Example".into(),
            url: None,
            url_origin: None,
            username: None,
            password: None,
            source_type: source_type::M3U_LINK,
            enabled: true,
            user_agent: None,
            stream_user_agent: None,
            last_updated: None,
        };
        let valid = b"#EXTM3U\n#EXTINF:-1,Existing\nhttps://example.test/old\n";
        refresh_playlist(&mut db, source.clone(), valid.as_slice()).unwrap();
        db.execute_batch("UPDATE channels SET modified = 100; UPDATE sources SET last_updated = 100;")
            .unwrap();

        for invalid in [
            b"<html>Temporarily unavailable</html>".as_slice(),
            b"#EXTM3U\n#EXTINF:-1,New\nhttps://example.test/new\n#EXTINF:-1,Truncated\n".as_slice(),
        ] {
            assert!(refresh_playlist(&mut db, source.clone(), invalid).is_err());
            let catalog: (i64, String, i64) = db
                .query_row(
                    "SELECT COUNT(*), MIN(channels.url), MIN(sources.last_updated)
                     FROM channels JOIN sources ON sources.id = channels.source_id",
                    [],
                    |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
                )
                .unwrap();
            assert_eq!(catalog, (1, "https://example.test/old".into(), 100));
        }
    }

    #[test]
    fn test_get_channel_from_lines() {
        get_channel_from_lines(r#"#EXTINF:-1 tvg-id="Amazing Channel" tvg-name="Amazing Channel" tvg-logo="http://myurl.local/logos/amazing/amazing-1.png" group-title="The Best Channels"#.to_string()
       , r#"http://myurl.local/1234/1234/1234"#.to_string(), 0).unwrap();
        get_channel_from_lines(r#"#EXTINF:-1 tvg-id="Amazing Channel" tvg-name="" tvg-logo="http://myurl.local/logos/amazing/amazing-1.png" group-title="The Best Channels"#.to_string()
       , r#"http://myurl.local/1234/1234/1234"#.to_string(), 0).unwrap();
        assert!(get_channel_from_lines(r#"#EXTINF:-1 tvg-id="" tvg-name="" tvg-logo="http://myurl.local/logos/amazing/amazing-1.png" group-title="The Best Channels"#.to_string()
       , r#"http://myurl.local/1234/1234/1234"#.to_string(), 0).is_err());
        assert!(get_channel_from_lines(r#"#EXTINF:-1 tvg-id=" " tvg-name="" tvg-logo="http://myurl.local/logos/amazing/amazing-1.png" group-title="The Best Channels"#.to_string()
       , r#"http://myurl.local/1234/1234/1234"#.to_string(), 0).is_err());
        assert!(get_channel_from_lines(r#"#EXTINF:-1 tvg-id="Id Of Channel" tvg-name="Name Of Channel" tvg-logo="http://myurl.local/amazing/stuff.png" group-title="|EU| FRANCE HEVC",Alt Name Of Channel"#.to_string(), "http://myurl.local/1111/1111.ts".to_string(), 0).unwrap().name == "Name Of Channel");
        assert_eq!(
            get_channel_from_lines(
                r#"#EXTINF:-1 tvg-id="Id Of Channel" tvg-name="","#.to_string(),
                "https://example.test/stream".to_string(),
                0,
            )
            .unwrap()
            .name,
            "Id Of Channel"
        );
        assert!(get_channel_from_lines(r#"#EXTINF:-1 tvg-id="Id Of Channel" tvg-name="" tvg-logo="http://myurl.local/amazing/stuff.png" group-title="|EU| FRANCE HEVC",Alt Name Of Channel"#.to_string(), "http://myurl.local/1111/1111.ts".to_string(), 0).unwrap().name == "Alt Name Of Channel");
    }
}
