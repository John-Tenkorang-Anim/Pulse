package src.pulse.model;

import src.pulse.util.PulseConstants;

/**
 * Mutable state object representing the deep learning autoencoder weights
 * for a specific endpoint. It maps latency history to mathematical models
 * to produce anomaly scores.
 */
public class AnomalyModel {
    private final String host;
    private final int port;
    private double[][] inputWeights;
    private double[][] outputWeights;
    private double[] inputBias;
    private double[] outputBias;
    private boolean trained;
    private int sampleCount;
    
    public static final int AUTOENCODER_INPUT_SIZE = PulseConstants.AUTOENCODER_INPUT_SIZE;
    public static final int AUTOENCODER_HIDDEN_SIZE = PulseConstants.AUTOENCODER_HIDDEN_SIZE;

    /**
     * Constructs a blank AnomalyModel for a given endpoint.
     * 
     * @param host the target host
     * @param port the target port
     */
    public AnomalyModel(String host, int port) {
        this.host = host;
        this.port = port;
        this.inputWeights = new double[AUTOENCODER_HIDDEN_SIZE][AUTOENCODER_INPUT_SIZE];
        this.outputWeights = new double[AUTOENCODER_INPUT_SIZE][AUTOENCODER_HIDDEN_SIZE];
        this.inputBias = new double[AUTOENCODER_HIDDEN_SIZE];
        this.outputBias = new double[AUTOENCODER_INPUT_SIZE];
        this.trained = false;
        this.sampleCount = 0;
    }

    public void setInputWeights(double[][] inputWeights) {this.inputWeights = inputWeights;}

    public void setOutputWeights(double[][] outputWeights) {this.outputWeights = outputWeights;}

    public void setInputBias(double[] inputBias) {this.inputBias = inputBias;}

    public void setOutputBias(double[] outputBias) {this.outputBias = outputBias;}

    public void setTrained(boolean trained) {this.trained = trained;}

    public void setSampleCount(int sampleCount) {this.sampleCount = sampleCount;}
    public String getHost() {return host;}

    public int getPort() {return port;}

    public double[][] getInputWeights() {return inputWeights;}

    public double[][] getOutputWeights() {return outputWeights;}

    public double[] getInputBias() {return inputBias;}

    public double[] getOutputBias() {return outputBias;}

    public boolean isTrained() {return trained;}

    public int getSampleCount() {return sampleCount;}

}
