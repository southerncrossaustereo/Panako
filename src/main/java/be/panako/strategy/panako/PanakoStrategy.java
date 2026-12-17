/***************************************************************************
*                                                                          *
* Panako - acoustic fingerprinting                                         *
* Copyright (C) 2014 - 2022 - Joren Six / IPEM                             *
*                                                                          *
* This program is free software: you can redistribute it and/or modify     *
* it under the terms of the GNU Affero General Public License as           *
* published by the Free Software Foundation, either version 3 of the       *
* License, or (at your option) any later version.                          *
*                                                                          *
* This program is distributed in the hope that it will be useful,          *
* but WITHOUT ANY WARRANTY; without even the implied warranty of           *
* MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the            *
* GNU Affero General Public License for more details.                      *
*                                                                          *
* You should have received a copy of the GNU Affero General Public License *
* along with this program.  If not, see <http://www.gnu.org/licenses/>     *
*                                                                          *
****************************************************************************
*    ______   ________   ___   __    ________   ___   ___   ______         *
*   /_____/\ /_______/\ /__/\ /__/\ /_______/\ /___/\/__/\ /_____/\        *
*   \:::_ \ \\::: _  \ \\::\_\\  \ \\::: _  \ \\::.\ \\ \ \\:::_ \ \       *
*    \:(_) \ \\::(_)  \ \\:. `-\  \ \\::(_)  \ \\:: \/_) \ \\:\ \ \ \      *
*     \: ___\/ \:: __  \ \\:. _    \ \\:: __  \ \\:. __  ( ( \:\ \ \ \     *
*      \ \ \    \:.\ \  \ \\. \`-\  \ \\:.\ \  \ \\: \ )  \ \ \:\_\ \ \    *
*       \_\/     \__\/\__\/ \__\/ \__\/ \__\/\__\/ \__\/\__\/  \_____\/    *
*                                                                          *
****************************************************************************
*                                                                          *
*                              Panako                                      *
*                       Acoustic Fingerprinting                            *
*                                                                          *
****************************************************************************/


package be.panako.strategy.panako;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.logging.Logger;

import be.panako.strategy.QueryResult;
import be.panako.strategy.QueryResultHandler;
import be.panako.strategy.Strategy;
import be.panako.strategy.panako.storage.*;
import be.panako.util.*;
import be.tarsos.dsp.AudioDispatcher;
import be.tarsos.dsp.io.jvm.AudioDispatcherFactory;
import be.tarsos.dsp.util.PitchConverter;

/**
 * The main interface to the Panako implementation
 */
public class PanakoStrategy extends Strategy {
	private static final int MAX_TIME = 5_000_000;
	
	private final static Logger LOG = Logger.getLogger(PanakoStrategy.class.getName());

	private final int latency;

	private final PanakoStorage db;

	/**
	 * Create a new instance
	 */
	public PanakoStrategy(){

		if(!Config.getBoolean(Key.PANAKO_USE_GPU_EP_EXTRACTOR)) {
			//determine the Gaborator latency to make sure the block time to seconds
			//conversion is always correct!
			int size = Config.getInt(Key.PANAKO_AUDIO_BLOCK_SIZE);
			PanakoEventPointProcessor eventPointProcessor = new PanakoEventPointProcessor(size);
			latency = eventPointProcessor.latency();
			LOG.info(String.format("Gaborator latency is %d samples", latency));
			eventPointProcessor.processingFinished();
		}else{
			latency=0;
		}

		PanakoStorage db;
		if (Config.get(Key.PANAKO_STORAGE).equalsIgnoreCase("LMDB")) {
			db = PanakoStorageKV.getInstance();
		}else if (Config.get(Key.PANAKO_STORAGE).equalsIgnoreCase("FILE")) {
			db = PanakoStorageFile.getInstance();
		}else {
			db = PanakoStorageMemory.getInstance();
		}
		if(Config.getBoolean(Key.PANAKO_CACHE_TO_FILE) && db != PanakoStorageFile.getInstance()) {
			LOG.info("Using "+ db.getClass().getSimpleName() + " storage with caching front.");
			db = new PanakoCachingStorage(PanakoStorageFile.getInstance(),db);
		}else {
			LOG.info("Using " + db.getClass().getSimpleName() + " as storage.");
		}
		this.db = db;
	}

	private PanakoStorage getStorage(){
		return db;
	}
	
	@Override
	public double store(String resource, String description) {
		PanakoStorage db = getStorage();
		List<PanakoFingerprint> prints = toFingerprints(resource);
		
		int resourceID = FileUtils.getIdentifier(resource);
		//store
		for(PanakoFingerprint print : prints) {
			long hash = print.hash();
			db.addToStoreQueue(hash, resourceID, print.t1,print.f1);
		}
		db.processStoreQueue();

		//store meta-data as well
		float duration = 0;
		if(prints.size() != 0) {
			duration = blocksToSeconds(prints.get(prints.size()-1).t3);
			LOG.info(String.format("Stored %d fingerprints for '%s', id: %d", prints.size() , resource ,resourceID));
		}else {
			LOG.warning("Warning: no prints extracted for " + resource);
		}
		int numberOfPrints = prints.size();
		
		db.storeMetadata((long) resourceID,resource,duration,numberOfPrints);
		
		//storage is done: 
		//try to clear memory
		System.gc();
		
		return duration;
	}

	@Override
	public double delete(String resource) {

		PanakoStorage db = getStorage();
		
		List<PanakoFingerprint> prints = toFingerprints(resource);
		
		int resourceID = FileUtils.getIdentifier(resource);
		//delete
		for(PanakoFingerprint print : prints) {
			long hash = print.hash();
			db.addToDeleteQueue(hash, resourceID, print.t1,print.f1);
		}
		db.processDeleteQueue();
		
		//delete meta-data as well
		float duration = 0;
		if(prints.size() != 0) {
			duration = blocksToSeconds(prints.get(prints.size()-1).t3);
		}else {
			LOG.warning("Warning: no prints extracted for " + resource);
		}

		db.deleteMetadata((long) resourceID);
		
		//storage is done: 
		//try to clear memory
		System.gc();
		
		return duration;
	}
	
	private List<PanakoFingerprint> toFingerprints(String resource){
		return toFingerprints(resource,0,MAX_TIME);
	}
	
	private List<PanakoFingerprint> toFingerprints(String resource,double startTimeOffset,double numberOfSeconds){

		if(Config.getBoolean(Key.PANAKO_USE_CACHED_PRINTS)) {
			String folder = Config.get(Key.PANAKO_CACHE_FOLDER);
			folder = FileUtils.expandHomeDir(folder);
			String tdbPath =  FileUtils.combine(folder,resolve(resource) + ".tdb");

			if(FileUtils.exists(tdbPath)) {
				List<PanakoFingerprint> prints = new ArrayList<>();
				List<long[]> printData = readFingerprintFile(tdbPath);
				for(long[] data : printData) {
					long fingerprintHash = data[0];
					int t1 = (int) data[2];
					int f1 = (int) data[3];
					float t1InSeconds = blocksToSeconds(t1);

					//skip all fingerprints after stop time
					if(t1InSeconds > startTimeOffset + numberOfSeconds)
						break;
					//only add prints if they are after the start time offset
					if(t1InSeconds >= startTimeOffset)
						prints.add(new PanakoFingerprint(fingerprintHash,t1,f1));
				}
				LOG.info(String.format("Read %d cached fingerprints from file '%s' (start: %.3f sec, stop: %.3f sec) for '%s'", prints.size(),tdbPath,startTimeOffset,startTimeOffset+numberOfSeconds,resource));
				return prints;
			}else{
				LOG.info(String.format("Could not read cached fingerprints from file '%s' for '%s'",tdbPath,resource));
			}
		} //else no cached prints are found

		if(Config.getBoolean(Key.PANAKO_USE_GPU_EP_EXTRACTOR)){
			List<PanakoFingerprint> prints = new PanakoGPUEventPointProcessor().extractFingerprints(resource);
			List<PanakoFingerprint> filteredPrints = new ArrayList<>();
			for(PanakoFingerprint print : prints) {
				float t1InSeconds = blocksToSeconds(print.t1);
				//skip all fingerprints after stop time
				if(t1InSeconds > startTimeOffset + numberOfSeconds)
					break;
				//only add prints if they are after the start time offset
				if(t1InSeconds >= startTimeOffset)
					filteredPrints.add(print);
			}
			return filteredPrints;
		}else{
			int samplerate, size, overlap;
			samplerate = Config.getInt(Key.PANAKO_SAMPLE_RATE);
			size = Config.getInt(Key.PANAKO_AUDIO_BLOCK_SIZE);
			overlap = Config.getInt(Key.PANAKO_AUDIO_BLOCK_OVERLAP);

			AudioDispatcher d;

			if(numberOfSeconds==MAX_TIME)
				d = AudioDispatcherFactory.fromPipe(resource, samplerate, size, overlap,startTimeOffset);
			else
				d = AudioDispatcherFactory.fromPipe(resource, samplerate, size, overlap,startTimeOffset,numberOfSeconds);

			PanakoEventPointProcessor eventPointProcessor = new PanakoEventPointProcessor(size);
			d.addAudioProcessor(eventPointProcessor);
			d.run();

			return eventPointProcessor.getFingerprints();
		}

	}

	private float blocksToSeconds(int t) {
		float timeResolution = Config.getFloat(Key.PANAKO_TRANSF_TIME_RESOLUTION);
		float sampleRate = Config.getFloat(Key.PANAKO_SAMPLE_RATE);
		
		return t * (timeResolution/sampleRate) + latency/(float) sampleRate;
	}
	
	private float binToHz(int f) {
		float minFreq = Config.getFloat(Key.PANAKO_TRANSF_MIN_FREQ);
		float binsPerOctave = Config.getFloat(Key.PANAKO_TRANSF_BANDS_PER_OCTAVE);
		float centsPerBin = 1200.0f / binsPerOctave;
		
		float diffFromMinFreqInCents = f * centsPerBin;
		float minFreqInAbsCents = (float) PitchConverter.hertzToAbsoluteCent(minFreq);
		float binInAbsCents = minFreqInAbsCents + diffFromMinFreqInCents;
		
		return (float) PitchConverter.absoluteCentToHertz(binInAbsCents);
	}

	// Prefer the offset nearest zero on ties, then the smaller signed value.
	static int mostCommonDeltaTforHitList(List<PanakoMatch> hitList) {
		Map<Integer, Integer> counts = new HashMap<>();
		int maxCount = 0;
		int mode = 0;
		for (PanakoMatch hit : hitList) {
			int delta = hit.deltaT();
			int count = counts.merge(delta, 1, Integer::sum);
			int distance = Long.compare(Math.abs((long) delta), Math.abs((long) mode));
			if (count > maxCount || (count == maxCount && (distance < 0 || (distance == 0 && delta < mode)))) {
				maxCount = count;
				mode = delta;
			}
		}
		return mode;
	}

	@Override
	public void query(String query, int maxNumberOfResults, Set<Integer> avoid, QueryResultHandler handler) {
		query(query,maxNumberOfResults,avoid,handler,0,MAX_TIME);
	}

	// Look up each hash once, preserving the time and frequency of every occurrence.
	static Map<Integer, List<PanakoMatch>> queryHits(PanakoStorage db, List<PanakoFingerprint> prints,
	                                               int queryRange, Set<Integer> avoid) {
		Map<Long, List<PanakoFingerprint>> points = new HashMap<>();
		for (PanakoFingerprint print : prints) {
			long hash = print.hash();
			List<PanakoFingerprint> occurrences = points.computeIfAbsent(hash, key -> new ArrayList<>(1));
			if (occurrences.isEmpty()) db.addToQueryQueue(hash);
			occurrences.add(print);
		}

		StopWatch w = new StopWatch();
		Map<Long, List<PanakoHit>> matches = new HashMap<>();
		db.processQueryQueue(matches, queryRange, avoid);
		Map<Integer, List<PanakoMatch>> hitsPerIdentifier = new HashMap<>();
		matches.forEach((hash, dbHits) -> {
			for (PanakoFingerprint point : points.get(hash)) {
				for (PanakoHit dbHit : dbHits) {
					PanakoMatch hit = new PanakoMatch();
					hit.identifier = dbHit.resourceID;
					hit.matchTime = dbHit.t;
					hit.originalHash = dbHit.originalHash;
					hit.matchedNearHash = dbHit.matchedNearHash;
					hit.queryTime = point.t1;
					hit.queryF1 = point.f1;
					hit.matchF1 = dbHit.f;
					hitsPerIdentifier.computeIfAbsent(hit.identifier, id -> new ArrayList<>()).add(hit);
				}
			}
		});
		LOG.info(String.format("Query for %d prints, %d matches in %s", prints.size(), matches.size(), w.formattedToString()));
		return hitsPerIdentifier;
	}

	private void query(String query, int maxNumberOfResults, Set<Integer> avoid, QueryResultHandler handler, double startTimeOffset,double numberOfSeconds ) {
		
		final String queryPath ;
		List<PanakoFingerprint> prints;
		if(numberOfSeconds != MAX_TIME) {
			queryPath = query + "-" + startTimeOffset + "_" + (startTimeOffset+numberOfSeconds);
			prints = toFingerprints(query,startTimeOffset,numberOfSeconds);
		}else {
			queryPath = query;
			prints = toFingerprints(query);
		}

		lookupFingerprints(queryPath, prints, maxNumberOfResults, avoid, handler);
	}

	@Override
	public byte[] extract(String resource) {
		return PanakoFingerprintCodec.encode(toFingerprints(resource));
	}

	@Override
	public void queryFingerprints(byte[] blob, int maxNumberOfResults, Set<Integer> avoid, QueryResultHandler handler) {
		List<PanakoFingerprint> prints = PanakoFingerprintCodec.decode(blob);
		lookupFingerprints("<fingerprint-blob>", prints, maxNumberOfResults, avoid, handler);
	}

	/**
	 * Original object-per-hit implementation of {@link #lookupFingerprints}. Retained only so
	 * tests can check the streaming implementation returns the same results; do not call it
	 * from production code.
	 */
	void lookupFingerprintsLegacy(String queryPath, List<PanakoFingerprint> prints, int maxNumberOfResults, Set<Integer> avoid, QueryResultHandler handler) {
		PanakoStorage db = getStorage();
		int queryRange = Config.getInt(Key.PANAKO_QUERY_RANGE);
		Map<Integer, List<PanakoMatch>> hitsPerIdentifier = queryHits(db, prints, queryRange, avoid);
		final List<QueryResult> queryResults = new ArrayList<>();

		 int minimumUnfilteredHits = Config.getInt(Key.PANAKO_MIN_HITS_UNFILTERED);
		 int minimumFilteredHits = Config.getInt(Key.PANAKO_MIN_HITS_FILTERED);
		 
		 List<Integer> matchesToDelete = new ArrayList<>();
		 hitsPerIdentifier.forEach((identifier, hitlist) -> {
			 if(hitlist.size() < minimumUnfilteredHits) {
				 matchesToDelete.add(identifier);
			 }
		 });
		 
		 matchesToDelete.forEach( identifier ->{
			 hitsPerIdentifier.remove(identifier);
		 });
		 
		 hitsPerIdentifier.forEach((identifier, hitlist) -> {
			 
			 //sort by query time
			 Collections.sort(hitlist, (Comparator<? super PanakoMatch>) (PanakoMatch a, PanakoMatch b) -> Integer.valueOf(a.queryTime).compareTo(Integer.valueOf(b.queryTime)));
			
			 //view the first and last hits (max 250)
			 int maxPartListSize = Config.getInt(Key.PANAKO_HIT_PART_MAX_SIZE);
			 int partDivider = Config.getInt(Key.PANAKO_HIT_PART_DIVIDER);
			 int partListLength = Math.min(maxPartListSize,Math.max(minimumUnfilteredHits,hitlist.size()/partDivider));
			 List<PanakoMatch> firstHits = hitlist.subList(0, partListLength);
			 List<PanakoMatch> lastHits  = hitlist.subList(hitlist.size() - partListLength, hitlist.size());
			 
			// First hit with the most common offset.
			 float y1 = mostCommonDeltaTforHitList(firstHits);
			 float x1 = 0;
			 float frequencyFactor = 0;
			 for(int i = 0 ; i < firstHits.size() ; i++) {
				 PanakoMatch hit = firstHits.get(i);
				 int diff = hit.deltaT();
				 if(diff == y1) {
					 x1 = hit.queryTime;
					 frequencyFactor = binToHz(hit.matchF1) / binToHz(hit.queryF1);
					 break;
				 }
			 }

			// Last hit with the most common offset.
			 float y2 = mostCommonDeltaTforHitList(lastHits);
			 float x2 = 0;
			 for(int i = lastHits.size() - 1 ; i >= 0 ; i--) {
				 PanakoMatch hit = lastHits.get(i);
				 int diff = hit.deltaT();
				 if(diff == y2) {
					 x2 = hit.queryTime;
					 break;
				 }
			 }
			 	 
			 float slope = (y2-y1)/(x2-x1);
			 float offset = -x1 * slope + y1;
			 float timeFactor = 1.0f/(1-slope);
			 	 
			 //System.out.printf("slope %f offset %f  timefactor %f  freqfactor %f \n",slope,offset,timeFactor,frequencyFactor);
			 
			 //threshold in time bins
			 double threshold = Config.getFloat(Key.PANAKO_QUERY_RANGE);
			 
			 //only continue processing when time factor is reasonable
			 if(timeFactor > Config.getFloat(Key.PANAKO_MIN_TIME_FACTOR) && timeFactor < Config.getFloat(Key.PANAKO_MAX_TIME_FACTOR) && 
					 frequencyFactor> Config.getFloat(Key.PANAKO_MIN_FREQ_FACTOR) &&  frequencyFactor < Config.getFloat(Key.PANAKO_MAX_FREQ_FACTOR)	 ) {
				 List<PanakoMatch> filteredHits = new ArrayList<>();
				 
				 hitlist.forEach( hit ->{				 
					 float yActual = hit.deltaT();
					 float x = hit.queryTime;
					 float yPredicted = slope * x + offset;
					 
					 //should be within an expected range
					 boolean yInExpectedRange = Math.abs(yActual-yPredicted) <= threshold ; 
					 
					 //if(hit.identifier!= FileUtils.getIdentifier(queryPath))
						 //System.out.printf("pred: %f  actual: %f   dif abs: %f  threshold %f \n",yPredicted, yActual,Math.abs(yActual-yPredicted), threshold);
					 
					 if(yInExpectedRange) {
						 filteredHits.add(hit);
					 }
				 });
				 
				 //ignore resources with too few filtered hits remaining
				 if(filteredHits.size() > minimumFilteredHits) {
					 //System.out.println("Matches " + identifier + " matches filtered hits: " + filteredHits.size());
					 
					 float minDuration = Config.getFloat(Key.PANAKO_MIN_MATCH_DURATION);
					 float queryStart = blocksToSeconds(filteredHits.get(0).queryTime);
					 float queryStop = blocksToSeconds(filteredHits.get(filteredHits.size()-1).queryTime);
					 float duration = queryStop - queryStart;
					 
					 if(duration >= minDuration) {
						 int score = filteredHits.size();
						
						 
						 float refStart = blocksToSeconds(filteredHits.get(0).matchTime);
						 float refStop =  blocksToSeconds(filteredHits.get(filteredHits.size()-1).matchTime);
						 
						 //retrieve meta-data
						 PanakoResourceMetadata metadata = db.getMetadata((long) identifier);
						 String refPath = "metadata unavailable!";
						 if(metadata != null )
							 refPath = metadata.path;
						 
						 // Include both endpoints, even when the last hit falls on an exact second.
						 TreeSet<Integer> seconds = new TreeSet<>();
						 for (PanakoMatch hit : filteredHits) {
							 seconds.add((int) (blocksToSeconds(hit.matchTime) - refStart));
						 }
						 int span = seconds.last() - seconds.first() + 1;
						 float percentOfSecondsWithMatches = seconds.size() / (float) span;

						 if(percentOfSecondsWithMatches >= Config.getFloat(Key.PANAKO_MIN_SEC_WITH_MATCH)){
						 	QueryResult r = new QueryResult(queryPath,queryStart, queryStop, refPath, "" + identifier, refStart, refStop,  score, timeFactor, frequencyFactor,percentOfSecondsWithMatches);
						 	queryResults.add(r);
						 }
					 }
				 }
			 }			 
		 });
		 
		 if (queryResults.isEmpty()) {
			 handler.handleEmptyResult(QueryResult.emptyQueryResult(queryPath,0,0));
		 }else {
			 //sort results by score desc
			 queryResults.sort((Comparator<? super QueryResult>) (QueryResult a, QueryResult b) -> Integer.valueOf((int) b.score).compareTo(Integer.valueOf((int) a.score)));
			 //limit results to max number of results, if needed
			 List<QueryResult> finalResults = queryResults;
			 if(queryResults.size()>maxNumberOfResults) {
				 finalResults = queryResults.subList(0, maxNumberOfResults);
			 }
			 //handle the results in order (best score first)
			 for(QueryResult r : finalResults) {
				 handler.handleQueryResult(r);
			 }
		 }
	}
	
	/**
	 * Per-reference hit store: four parallel primitive arrays instead of a {@link PanakoHit}
	 * plus a {@link PanakoMatch} object per hit. A five-minute query against a large index
	 * produces millions of hits, so this is the difference between ~16 and ~100+ bytes of
	 * heap per hit.
	 */
	static final class HitBuffer {
		int size;
		int[] queryTime = new int[8];
		int[] matchTime = new int[8];
		int[] queryF1 = new int[8];
		int[] matchF1 = new int[8];

		void add(int qt, int mt, int qf, int mf) {
			if (size == queryTime.length) {
				int cap = size * 2;
				queryTime = java.util.Arrays.copyOf(queryTime, cap);
				matchTime = java.util.Arrays.copyOf(matchTime, cap);
				queryF1 = java.util.Arrays.copyOf(queryF1, cap);
				matchF1 = java.util.Arrays.copyOf(matchF1, cap);
			}
			queryTime[size] = qt;
			matchTime[size] = mt;
			queryF1[size] = qf;
			matchF1[size] = mf;
			size++;
		}

		int deltaT(int i) {
			return matchTime[i] - queryTime[i];
		}

		/** Reorders the hits by query time; ties keep insertion order (a stable sort). */
		void sortByQueryTime() {
			long[] keys = new long[size];
			for (int i = 0; i < size; i++) {
				// queryTime is a non-negative block index, so it sorts correctly in the high word
				keys[i] = ((long) queryTime[i] << 32) | i;
			}
			java.util.Arrays.sort(keys);
			int[] qt = new int[size], mt = new int[size], qf = new int[size], mf = new int[size];
			for (int i = 0; i < size; i++) {
				int from = (int) keys[i];
				qt[i] = queryTime[from];
				mt[i] = matchTime[from];
				qf[i] = queryF1[from];
				mf[i] = matchF1[from];
			}
			queryTime = qt; matchTime = mt; queryF1 = qf; matchF1 = mf;
		}
	}

	/** Same as {@link #mostCommonDeltaTforHitList} over hits {@code [from, to)} of a buffer. */
	static int mostCommonDeltaT(HitBuffer hits, int from, int to) {
		// Prefer the offset nearest zero on ties, then the smaller signed value.
		Map<Integer,Integer> counts = new HashMap<>();
		int maxCount = 0;
		int mode = 0;
		for (int i = from; i < to; i++) {
			int delta = hits.deltaT(i);
			int count = counts.merge(delta, 1, Integer::sum);
			int distance = Long.compare(Math.abs((long) delta), Math.abs((long) mode));
			if (count > maxCount || (count == maxCount && (distance < 0 || (distance == 0 && delta < mode)))) {
				maxCount = count;
				mode = delta;
			}
		}
		return mode;
	}

	/**
	 * Looks the query prints up and reports the best-aligned references. Same algorithm and
	 * thresholds as {@link #lookupFingerprintsLegacy}, but hits stream from the storage straight
	 * into a {@link HitBuffer} per reference, so peak heap is a small fraction of the original.
	 * The one behavioural difference: hits sharing a query time are ordered by arrival rather
	 * than by hash-map iteration order, which can only move a tie inside the first/last hit
	 * windows used to estimate the alignment.
	 */
	protected void lookupFingerprints(String queryPath, List<PanakoFingerprint> prints, int maxNumberOfResults, Set<Integer> avoid, QueryResultHandler handler) {
		PanakoStorage db = getStorage();

		// A hash can occur at several query times (a chorus, a repeated jingle). Look each hash up
		// once and pair every database hit with every occurrence, as queryHits does upstream.
		Map<Long,List<PanakoFingerprint>> occurrencesPerHash = new HashMap<>();
		for(PanakoFingerprint print : prints) {
			long hash = print.hash();
			List<PanakoFingerprint> occurrences = occurrencesPerHash.computeIfAbsent(hash, k -> new ArrayList<>(1));
			if (occurrences.isEmpty()) db.addToQueryQueue(hash);
			occurrences.add(print);
		}

		StopWatch w = new StopWatch();
		int queryRange = Config.getInt(Key.PANAKO_QUERY_RANGE);

		final Map<Integer,HitBuffer> hitsPerIdentifier = new HashMap<>();
		final long[] totalHits = {0};
		// Hits for one query hash arrive together, so cache its occurrences instead of a map lookup per hit.
		final long[] lastHash = {0};
		@SuppressWarnings("unchecked")
		final List<PanakoFingerprint>[] lastOccurrences = new List[1];
		db.processQueryQueue((originalHash, matchedNearHash, t, resourceID, f) -> {
			if (lastOccurrences[0] == null || lastHash[0] != originalHash) {
				lastHash[0] = originalHash;
				lastOccurrences[0] = occurrencesPerHash.get(originalHash);
			}
			HitBuffer buffer = hitsPerIdentifier.computeIfAbsent(resourceID, k -> new HitBuffer());
			for (PanakoFingerprint occurrence : lastOccurrences[0]) {
				buffer.add(occurrence.t1, t, occurrence.f1, f);
				totalHits[0]++;
			}
		}, queryRange, avoid);

		LOG.info(String.format("Query for %d prints (%d distinct hashes), %d hits over %d references in %s \n", prints.size(), occurrencesPerHash.size(), totalHits[0], hitsPerIdentifier.size(), w.formattedToString()));

		int minimumUnfilteredHits = Config.getInt(Key.PANAKO_MIN_HITS_UNFILTERED);
		int minimumFilteredHits = Config.getInt(Key.PANAKO_MIN_HITS_FILTERED);
		int maxPartListSize = Config.getInt(Key.PANAKO_HIT_PART_MAX_SIZE);
		int partDivider = Config.getInt(Key.PANAKO_HIT_PART_DIVIDER);
		double threshold = Config.getFloat(Key.PANAKO_QUERY_RANGE);
		float minTimeFactor = Config.getFloat(Key.PANAKO_MIN_TIME_FACTOR);
		float maxTimeFactor = Config.getFloat(Key.PANAKO_MAX_TIME_FACTOR);
		float minFreqFactor = Config.getFloat(Key.PANAKO_MIN_FREQ_FACTOR);
		float maxFreqFactor = Config.getFloat(Key.PANAKO_MAX_FREQ_FACTOR);
		float minDuration = Config.getFloat(Key.PANAKO_MIN_MATCH_DURATION);
		float minSecWithMatch = Config.getFloat(Key.PANAKO_MIN_SEC_WITH_MATCH);

		final List<QueryResult> queryResults = new ArrayList<>();

		for (Map.Entry<Integer,HitBuffer> entry : hitsPerIdentifier.entrySet()) {
			int identifier = entry.getKey();
			HitBuffer hits = entry.getValue();
			int n = hits.size;
			if (n < minimumUnfilteredHits)
				continue;

			hits.sortByQueryTime();

			//view the first and last hits (max 250)
			int partListLength = Math.min(maxPartListSize, Math.max(minimumUnfilteredHits, n / partDivider));

			//find the first x1 where delta t is equals to the most common delta t
			float y1 = mostCommonDeltaT(hits, 0, partListLength);
			float x1 = 0;
			float frequencyFactor = 0;
			for (int i = 0; i < partListLength; i++) {
				if (hits.deltaT(i) == y1) {
					x1 = hits.queryTime[i];
					frequencyFactor = binToHz(hits.matchF1[i]) / binToHz(hits.queryF1[i]);
					break;
				}
			}

			//find the last x2 where delta t is equals to the most common delta t
			float y2 = mostCommonDeltaT(hits, n - partListLength, n);
			float x2 = 0;
			for (int i = n - 1; i >= n - partListLength; i--) {
				if (hits.deltaT(i) == y2) {
					x2 = hits.queryTime[i];
					break;
				}
			}

			float slope = (y2-y1)/(x2-x1);
			float offset = -x1 * slope + y1;
			float timeFactor = 1.0f/(1-slope);

			//only continue processing when time factor is reasonable
			if (!(timeFactor > minTimeFactor && timeFactor < maxTimeFactor &&
					frequencyFactor > minFreqFactor && frequencyFactor < maxFreqFactor))
				continue;

			// indices of hits within the expected range of the alignment line, in query-time order
			int[] kept = new int[n];
			int filtered = 0;
			for (int i = 0; i < n; i++) {
				float yActual = hits.deltaT(i);
				float yPredicted = slope * hits.queryTime[i] + offset;
				if (Math.abs(yActual-yPredicted) <= threshold)
					kept[filtered++] = i;
			}

			//ignore resources with too few filtered hits remaining
			if (filtered <= minimumFilteredHits)
				continue;

			int first = kept[0];
			int last = kept[filtered - 1];
			float queryStart = blocksToSeconds(hits.queryTime[first]);
			float queryStop = blocksToSeconds(hits.queryTime[last]);
			if (queryStop - queryStart < minDuration)
				continue;

			int score = filtered;
			float refStart = blocksToSeconds(hits.matchTime[first]);
			float refStop = blocksToSeconds(hits.matchTime[last]);

			//count the seconds of the reference that hold at least one aligned hit
			// over the span between the first and last such second, both endpoints included (≤ 1)
			java.util.Set<Integer> secondsWithMatches = new java.util.HashSet<>();
			int firstSecond = Integer.MAX_VALUE;
			int lastSecond = Integer.MIN_VALUE;
			for (int k = 0; k < filtered; k++) {
				int second = (int) (blocksToSeconds(hits.matchTime[kept[k]]) - refStart);
				secondsWithMatches.add(second);
				firstSecond = Math.min(firstSecond, second);
				lastSecond = Math.max(lastSecond, second);
			}
			int span = lastSecond - firstSecond + 1;
			float percentOfSecondsWithMatches = secondsWithMatches.size() / (float) span;

			if (percentOfSecondsWithMatches >= minSecWithMatch) {
				PanakoResourceMetadata metadata = db.getMetadata((long) identifier);
				String refPath = metadata != null ? metadata.path : "metadata unavailable!";
				queryResults.add(new QueryResult(queryPath, queryStart, queryStop, refPath, "" + identifier, refStart, refStop, score, timeFactor, frequencyFactor, percentOfSecondsWithMatches));
			}
		}

		if (queryResults.isEmpty()) {
			handler.handleEmptyResult(QueryResult.emptyQueryResult(queryPath,0,0));
		} else {
			//sort results by score desc
			queryResults.sort((QueryResult a, QueryResult b) -> Integer.valueOf((int) b.score).compareTo(Integer.valueOf((int) a.score)));
			List<QueryResult> finalResults = queryResults;
			if (queryResults.size() > maxNumberOfResults) {
				finalResults = queryResults.subList(0, maxNumberOfResults);
			}
			for (QueryResult r : finalResults) {
				handler.handleQueryResult(r);
			}
		}
	}

	@Override
	public void monitor(String query, int maxNumberOfReqults, Set<Integer> avoid, QueryResultHandler handler) {
		int overlapInSeconds = Config.getInt(Key.MONITOR_OVERLAP); // 5
		int stepSizeInSeconds = Config.getInt(Key.MONITOR_STEP_SIZE); //25
		
		float totalDuration = AudioFileUtils.audioFileDurationInSeconds(new File(query));
		
		//Steps: 0-25s ; 20-45s ; 40-65s ...
		int actualStep = stepSizeInSeconds - overlapInSeconds;//20s
		for(int t = 0 ; t + stepSizeInSeconds < totalDuration; t += actualStep ) {			
			query(query,maxNumberOfReqults,avoid,handler,t,stepSizeInSeconds);
		}
	}

	@Override
	public boolean hasResource(String resource) {
		int identifier = FileUtils.getIdentifier(resource);
		PanakoStorage db = getStorage();

		return db.getMetadata(identifier) != null;
	}

	@Override
	public boolean isStorageAvailable() {
		return true;
	}

	@Override
	public void printStorageStatistics() {
		getStorage().printStatistics(true);
	}

	@Override
	public String resolve(String filename) {
		return "" + FileUtils.getIdentifier(filename);
	}
	
	private List<long[]> readFingerprintFile(String fingerprintFilePath) {
		List<long[]> prints = new ArrayList<>();
		try {
			PanakoStorageFile fileDb = PanakoStorageFile.getInstance();
			final File file = new File(fingerprintFilePath);
			FileReader fileReader = new FileReader(file);
			final BufferedReader reader = new BufferedReader(fileReader);
			String inputLine = reader.readLine();
			while (inputLine != null) {
				long[] data = fileDb.dataFromLine(inputLine);
				prints.add(data);
				inputLine = reader.readLine();
			}
			reader.close();
		} catch (final IOException i1) {
			System.err.println("Can't open file:" + fingerprintFilePath);
			i1.printStackTrace();
		}
		return prints;
	}
	
	
	private void addToMap(TreeMap<Integer,float[]> map,int t,int f,float m) {
		if(!map.containsKey(t)) {
			map.put(t, new float[Config.getInt(Key.OLAF_SIZE)/2]);
		}
		map.get(t)[f]=m;
	}

	@Override
	public void print(String path, boolean sonicVisualizerOutput, boolean printOnlyEPs) {
		List<PanakoFingerprint> prints = toFingerprints(path);

		TreeMap<Integer,float[]> timeIndexedSpectralPeaks = new TreeMap<>();
		for(PanakoFingerprint print : prints) {
			addToMap(timeIndexedSpectralPeaks,print.t1,print.f1,print.m1);
			addToMap(timeIndexedSpectralPeaks,print.t2,print.f2,print.m2);
			addToMap(timeIndexedSpectralPeaks,print.t2,print.f2,print.m3);
		}
		float[] emptySpectrum = new float[Config.getInt(Key.OLAF_SIZE)/2];
		StringBuilder sb = new StringBuilder();
		for(int t = 0 ; t <= timeIndexedSpectralPeaks.lastKey();t++) {
			float[] spectrum = emptySpectrum;
			if(timeIndexedSpectralPeaks.containsKey(t))
				spectrum = timeIndexedSpectralPeaks.get(t);
			
			sb.append(blocksToSeconds(t)).append(",");
			for(int i = 0 ; i < spectrum.length ; i++) {
				sb.append(spectrum[i]).append(",");
			}
			sb.append("\n");
		}
		System.out.println(sb);
	}

	@Override
	public void clear() {
		getStorage().clear();
	}

	public String metadata(String path) {
		final PanakoStorage db = getStorage();
		long identifier = FileUtils.getIdentifier(path);
		PanakoResourceMetadata metaData = db.getMetadata(identifier);

		return String.format("%d ; %s ; %.3f (s) ; %d (#) ; %.3f (#/s)",metaData.identifier,metaData.path,metaData.duration,metaData.numFingerprints,metaData.printsPerSecond());
	}
}
