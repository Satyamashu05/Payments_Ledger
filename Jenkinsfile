pipeline {
    agent any

    options {
        skipDefaultCheckout(true)
        timestamps()
        disableConcurrentBuilds()
        buildDiscarder(logRotator(numToKeepStr: '20'))
    }

    triggers {
        githubPush()
        pollSCM('H/5 * * * *')
    }
    
    stages {
        stage('Checkout') {
            steps {
                checkout scm
                script {
                    env.IMAGE_TAG = sh(script: 'git rev-parse --short=7 HEAD', returnStdout: true).trim()
                }
                echo "Building commit ${env.IMAGE_TAG}"
            }
        }

        stage('Build') {
            steps {
                dir('app') {
                    sh './mvnw -B -q compile'
                }
            }
        }

        // Unit tests, Testcontainers integration tests (real Postgres) and concurrency tests.
        stage('Tests') {
            steps {
                dir('app') {
                    sh './mvnw -B test'
                }
            }
            post {
                always {
                    junit allowEmptyResults: true, testResults: 'app/target/surefire-reports/*.xml'
                }
            }
        }

        stage('Docker build') {
            steps {
                sh 'docker build -t payments-ledger:$IMAGE_TAG app'
            }
        }

        // Scan the image before it leaves this machine. Fails the build on any CRITICAL
        // vulnerability that has a fix available. Trivy is pinned to 0.69.3 by digest:
        // 0.69.4-0.69.6 and "latest" were compromised in a supply-chain attack (March 2026).
        stage('Trivy scan') {
            environment {
                TRIVY = 'aquasec/trivy:0.69.3@sha256:bcc376de8d77cfe086a917230e818dc9f8528e3c852f7b1aff648949b6258d1c'
            }
            steps {
                sh '''
                    TRIVY_RUN="docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v trivy-cache:/root/.cache $TRIVY image --quiet --ignore-unfixed"
                    echo "--- Report: HIGH and CRITICAL (for information) ---"
                    $TRIVY_RUN --severity HIGH,CRITICAL --exit-code 0 payments-ledger:$IMAGE_TAG
                    echo "--- Gate: fail on CRITICAL ---"
                    $TRIVY_RUN --severity CRITICAL --exit-code 1 payments-ledger:$IMAGE_TAG
                '''
            }
        }

        stage('Push to Docker Hub') {
            steps {
                withCredentials([usernamePassword(credentialsId: 'dockerhub',
                                                  usernameVariable: 'DOCKER_USER',
                                                  passwordVariable: 'DOCKER_PASS')]) {
                    sh '''
                        echo "$DOCKER_PASS" | docker login -u "$DOCKER_USER" --password-stdin
                        docker tag payments-ledger:$IMAGE_TAG $DOCKER_USER/payments-ledger:$IMAGE_TAG
                        docker push $DOCKER_USER/payments-ledger:$IMAGE_TAG
                    '''
                }
            }
        }

        stage('Deploy with Ansible') {
            steps {
                withCredentials([usernamePassword(credentialsId: 'dockerhub',
                                                  usernameVariable: 'DOCKER_USER',
                                                  passwordVariable: 'DOCKER_PASS')]) {
                    sh '''
                        ansible-playbook -i ansible/inventory.ini ansible/deploy.yml \
                          -e app_image=$DOCKER_USER/payments-ledger \
                          -e app_tag=$IMAGE_TAG
                    '''
                }
            }
        }
    }

    post {
        always {
            sh 'docker logout || true'
        }
        success {
            echo "Deployed ${env.IMAGE_TAG}"
        }
    }
}